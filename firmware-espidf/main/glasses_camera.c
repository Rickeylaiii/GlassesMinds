#include "glasses_ble.h"
#include <string.h>
#include <stdlib.h>
#include "driver/gpio.h"
#include "esp_heap_caps.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_camera.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "sdkconfig.h"

static const char *TAG = "glasses_camera";

#define CAMERA_XCLK GPIO_NUM_10

static const camera_config_t config = {
    .pin_pwdn = -1, .pin_reset = -1,
    .pin_xclk = CAMERA_XCLK, .pin_sccb_sda = 40, .pin_sccb_scl = 39,
    .pin_d0 = 15, .pin_d1 = 17, .pin_d2 = 18, .pin_d3 = 16,
    .pin_d4 = 14, .pin_d5 = 12, .pin_d6 = 11, .pin_d7 = 48,
    .pin_vsync = 38, .pin_href = 47, .pin_pclk = 13,
    .xclk_freq_hz = 10000000,
    .ledc_timer = LEDC_TIMER_0, .ledc_channel = LEDC_CHANNEL_0,
    .pixel_format = PIXFORMAT_JPEG, .frame_size = FRAMESIZE_SVGA,
    .jpeg_quality = CONFIG_GLASSES_CAMERA_JPEG_QUALITY,
    .fb_count = 1, .fb_location = CAMERA_FB_IN_PSRAM,
    .grab_mode = CAMERA_GRAB_WHEN_EMPTY,
};

// No PWDN pin is exposed on the Sense expansion board. Disconnect the clock
// peripheral from the pad and keep a defined low level between captures.
static void park_clock(void)
{
    ESP_ERROR_CHECK(gpio_reset_pin(CAMERA_XCLK));
    ESP_ERROR_CHECK(gpio_set_level(CAMERA_XCLK, 0));
    ESP_ERROR_CHECK(gpio_set_direction(CAMERA_XCLK, GPIO_MODE_OUTPUT));
}

static void close_camera(sensor_t *sensor)
{
    bool ov5640 = sensor && sensor->id.PID == OV5640_PID;
    if (ov5640 && (sensor->set_reg(sensor, 0x3008, 0x40, 0x40) != 0 ||
                   sensor->get_reg(sensor, 0x3008, 0x40) != 0x40))
        ESP_LOGW(TAG, "OV5640 standby not confirmed");
    esp_err_t err = esp_camera_deinit();
    if (err != ESP_OK) ESP_LOGE(TAG, "Camera deinit: %s", esp_err_to_name(err));
    park_clock();
}

static bool video_active(const glasses_link_t *owner)
{
    glasses_link_t link = glasses_ble_link();
    return link.connected && link.video_notify && link.session == owner->session &&
           link.video_subscription == owner->video_subscription;
}

static bool send_video_frame(const glasses_link_t *link, const camera_fb_t *fb)
{
    uint8_t packet[202];
    size_t capacity = link->mtu - 5;
    if (capacity > 200) capacity = 200;
    size_t offset = 0;
    uint16_t index = 0;
    while (video_active(link)) {
        size_t count = fb->len - offset;
        if (count > capacity) count = capacity;
        packet[0] = count ? index & 255 : 255;
        packet[1] = count ? index >> 8 : 255;
        memcpy(packet + 2, fb->buf + offset, count);
        esp_err_t err = glasses_ble_send(GLASSES_VIDEO, link, packet, count + 2);
        if (err == ESP_ERR_TIMEOUT) {
            vTaskDelay(1);
            continue;
        }
        if (err != ESP_OK) return false;
        if (!count) return true;
        offset += count;
        ++index;
    }
    return false;
}

static void run_video(const glasses_link_t *link)
{
    camera_config_t video = config;
    video.frame_size = FRAMESIZE_QVGA;
    video.jpeg_quality = 18;
    if (esp_camera_init(&video) != ESP_OK) {
        park_clock();
        vTaskDelay(pdMS_TO_TICKS(500));
        return;
    }
    sensor_t *sensor = esp_camera_sensor_get();
    if (sensor && sensor->id.PID == OV5640_PID) sensor->set_reg(sensor, 0x302c, 0xc0, 0);
    while (video_active(link)) {
        TickType_t started = xTaskGetTickCount();
        camera_fb_t *fb = esp_camera_fb_get();
        if (!fb) break;
        bool sent = send_video_frame(link, fb);
        esp_camera_fb_return(fb);
        if (!sent) break;
        vTaskDelayUntil(&started, pdMS_TO_TICKS(200));
    }
    close_camera(sensor);
}

static uint8_t *take_photo(size_t *length)
{
    *length = 0;
    esp_err_t err = esp_camera_init(&config);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Camera init: %s", esp_err_to_name(err));
        park_clock();
        return NULL;
    }
    sensor_t *sensor = esp_camera_sensor_get();
    bool ov5640 = sensor && sensor->id.PID == OV5640_PID;
    if (ov5640 && sensor->set_reg(sensor, 0x302c, 0xc0, 0) != 0)
        ESP_LOGW(TAG, "OV5640 drive strength write failed");

    uint8_t *jpeg = NULL;
    camera_fb_t *fb = esp_camera_fb_get();
    if (fb && fb->len >= 4 && fb->buf[0] == 0xff && fb->buf[1] == 0xd8 &&
        fb->buf[fb->len - 2] == 0xff && fb->buf[fb->len - 1] == 0xd9) {
        jpeg = heap_caps_malloc(fb->len, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
        if (jpeg) {
            memcpy(jpeg, fb->buf, fb->len);
            *length = fb->len;
        } else ESP_LOGE(TAG, "No PSRAM for JPEG copy");
    } else ESP_LOGE(TAG, "No complete JPEG (%u bytes)", fb ? (unsigned)fb->len : 0);
    if (fb) esp_camera_fb_return(fb);
    close_camera(sensor);
    ESP_LOGI(TAG, "XCLK off after capture (%u bytes)", (unsigned)*length);
    return jpeg;
}

static void camera_task(void *arg)
{
    (void)arg;
    uint8_t *frame = NULL;
    size_t length = 0;
    glasses_link_t owner = {0};
    bool capturing = false;
    int64_t interval_us = 0, next_capture = 0;
    size_t offset = 0;
    uint16_t sequence = 0;
    uint8_t packet[202];
    for (;;) {
        // A new command wakes the idle task immediately, including during a timed interval.
        glasses_link_t video_link = glasses_ble_link();
        if (!frame && video_link.connected && video_link.video_notify) {
            capturing = false;
            run_video(&video_link);
            continue;
        }
        TickType_t wait = portMAX_DELAY;
        if (frame) wait = pdMS_TO_TICKS(10);
        else if (capturing) {
            int64_t remaining = next_capture - esp_timer_get_time();
            wait = remaining > 0 ? pdMS_TO_TICKS((remaining + 999) / 1000) : 0;
        }
        glasses_photo_command_t command;
        bool received = glasses_ble_photo_command(&command, wait);
        glasses_link_t link = glasses_ble_link();
        if (!link.connected || !link.photo_notify || owner.session != link.session ||
            owner.photo_subscription != link.photo_subscription) {
            if (frame) free(frame);
            frame = NULL;
            capturing = false;
            owner = link;
        }
        for (; received; received = glasses_ble_photo_command(&command, 0)) {
            if (command.value == 2 || link.video_notify) continue;
            if (command.session != link.session ||
                command.photo_subscription != link.photo_subscription) continue;
            if (command.value == 0) {
                // Like the Arduino version, stop future captures; finish any current image.
                capturing = false;
            } else if (link.connected && link.photo_notify) {
                capturing = true;
                interval_us = (command.value == 1 || command.value == 255) ? 0 :
                              (int64_t)(command.value / 5) * 5000000;
                next_capture = 0;
                owner = link;
                ESP_LOGI(TAG, "Photo request: %u; interval=%lld ms", command.value, interval_us / 1000);
            }
        }
        int64_t now = esp_timer_get_time();
        if (capturing && !frame && now >= next_capture) {
            if (interval_us == 0) capturing = false;
            frame = take_photo(&length);
            next_capture = now + (interval_us ? interval_us : 1000000);
            if (!frame) {
                ESP_LOGE(TAG, "Camera capture failed");
            } else {
                offset = 0;
                sequence = 0;
                ESP_LOGI(TAG, "JPEG captured: %u bytes", (unsigned)length);
            }
        }
        if (frame) {
            // Recheck after the blocking capture: the peer may have disconnected.
            link = glasses_ble_link();
            if (!link.connected || !link.photo_notify || link.session != owner.session ||
                link.photo_subscription != owner.photo_subscription) {
                free(frame);
                frame = NULL;
                capturing = false;
                continue;
            }
            owner.mtu = link.mtu;
            bool end = offset == length;
            size_t count = length - offset;
            size_t capacity = link.mtu - 5; // ATT header + 16-bit photo packet index.
            if (capacity > 200) capacity = 200;
            if (count > capacity) count = capacity;
            // 0xffff is reserved for completion, never use it as a data index.
            if (!end && sequence == UINT16_MAX) {
                ESP_LOGE(TAG, "JPEG exceeds protocol packet limit");
                free(frame);
                frame = NULL;
                capturing = false;
                continue;
            }
            packet[0] = end ? 0xff : sequence & 0xff;
            packet[1] = end ? 0xff : sequence >> 8;
            if (count) memcpy(packet + 2, frame + offset, count);
            esp_err_t err = glasses_ble_send(GLASSES_PHOTO, &owner, packet, count + 2);
            if (err == ESP_OK) {
                if (end) {
                    ESP_LOGI(TAG, "JPEG queued: %u packets", sequence);
                    free(frame);
                    frame = NULL;
                } else {
                    offset += count;
                    ++sequence;
                }
            } // Queue full: retry the same index/data on the next tick.
        }
    }
}

void glasses_camera_start(void)
{
    park_clock();
    ESP_ERROR_CHECK(xTaskCreate(camera_task, "glasses_camera", 4096, NULL, 4, NULL) == pdPASS ?
                    ESP_OK : ESP_ERR_NO_MEM);
    ESP_LOGI(TAG, "Camera idle; XCLK low, waiting for photo command");
}

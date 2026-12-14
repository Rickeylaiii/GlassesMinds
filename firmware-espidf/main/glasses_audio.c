#include "glasses_ble.h"
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "driver/i2s_pdm.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_wn_models.h"
#include "model_path.h"
#include "sdkconfig.h"

static const char *TAG = "glasses_audio";
static i2s_chan_handle_t microphone;
static const esp_wn_iface_t *wake_net;
static model_iface_data_t *wake_model;
static int16_t *wake_frame;
static int wake_frame_size;

bool glasses_wake_init(void)
{
    srmodel_list_t *models = esp_srmodel_init("model");
    char *name = esp_srmodel_filter(models, ESP_WN_PREFIX, "jarvis");
    if (name) wake_net = esp_wn_handle_from_name(name);
    if (wake_net) wake_model = wake_net->create(name, DET_MODE_90);
    if (wake_model && wake_net->get_samp_rate(wake_model) == 16000 &&
        wake_net->get_channel_num(wake_model) == 1) {
        wake_frame_size = wake_net->get_samp_chunksize(wake_model);
        if (wake_frame_size > 0) wake_frame = calloc(wake_frame_size, sizeof(*wake_frame));
    }
    if (!wake_frame) {
        if (wake_model) wake_net->destroy(wake_model);
        if (models) esp_srmodel_deinit(models);
        ESP_LOGE(TAG, "WakeNet unavailable; check the Jarvis model partition");
        return false;
    }
    ESP_LOGI(TAG, "WakeNet %s ready: 16 kHz mono, %d samples/frame", name, wake_frame_size);
    return true;
}

// One microphone reader drives both WakeNet (16 kHz) and BLE audio (8 kHz).
static void detect_wake(const glasses_link_t *link, const int16_t *samples, size_t count)
{
    static int used;
    static int32_t baseline;
    static bool armed;
    static unsigned warmup;
    static int gain;
    static int peak;
    static int interval_peak;
    static int64_t next_level;
    static uint32_t session, subscription;
    static int64_t resume_at;
    if (!wake_frame) return;
    bool enabled = link->connected && link->wake_notify && !link->audio_notify && !link->video_notify;
    if (armed && (!enabled || session != link->session || subscription != link->wake_subscription)) {
        armed = false;
        used = 0;
    }
    if (!enabled || !count || esp_timer_get_time() < resume_at) return;
    if (!armed) {
        session = link->session;
        subscription = link->wake_subscription;
        baseline = samples[0] * 256;
        peak = interval_peak = 0;
        gain = 12;
        next_level = esp_timer_get_time() + 2000000;
        // WakeNet9 Jarvis clean() faults in ESP-SR 2.6.2. Let fresh frames
        // replace the previous context before accepting a new detection.
        warmup = 0;
        armed = true;
    }
    for (size_t i = 0; i < count; ++i) {
        // Remove microphone DC before applying gain. Keep the original BLE signal intact.
        baseline += (samples[i] * 256 - baseline) / 64;
        int32_t centered = samples[i] - baseline / 256;
        if (centered > INT16_MAX) centered = INT16_MAX;
        if (centered < INT16_MIN) centered = INT16_MIN;
        wake_frame[used++] = (int16_t)centered;
        if (abs(centered) > peak) peak = abs(centered);
        if (used != wake_frame_size) continue;
        used = 0;
        // Limit peaks immediately, recover gain gradually between syllables.
        int target = 14000 / (peak ? peak : 1);
        if (target > 24) target = 24;
        if (target < 1) target = 1;
        if (gain > target) gain = target;
        else if (gain < target) ++gain;
        for (int j = 0; j < wake_frame_size; ++j) {
            wake_frame[j] = (int16_t)(wake_frame[j] * gain);
        }
        if (peak > interval_peak) interval_peak = peak;
        peak = 0;
        if (esp_timer_get_time() >= next_level) {
            ESP_LOGI(TAG, "Wake input: raw peak=%d gain=%d", interval_peak, gain);
            interval_peak = 0;
            next_level = esp_timer_get_time() + 2000000;
        }
        wakenet_state_t result_state = wake_net->detect(wake_model, wake_frame);
        if (warmup < 8) { ++warmup; continue; }
        if (result_state != WAKENET_DETECTED) continue;
        const uint8_t jarvis = 1;
        esp_err_t result = glasses_ble_send(GLASSES_WAKE, link, &jarvis, sizeof(jarvis));
        ESP_LOGI(TAG, "Jarvis detected, notification: %s", esp_err_to_name(result));
        armed = false;
        resume_at = esp_timer_get_time() + 2000000;
        return;
    }
}

static int16_t amplify(int16_t sample)
{
    int32_t value = (int32_t)sample * CONFIG_GLASSES_AUDIO_GAIN;
    if (value > INT16_MAX) value = INT16_MAX;
    if (value < INT16_MIN) value = INT16_MIN;
    return (int16_t)value;
}

#if CONFIG_GLASSES_CODEC_MULAW
static uint8_t linear_to_mulaw(int16_t sample)
{
    // G.711 mu-law, equivalent to the original firmware's linear2ulaw.
    int value = sample;
    int mask = 0xff;
    if (value < 0) {
        value = -value;
        mask = 0x7f;
    }
    value += 0x84;
    int segment = 0;
    for (int limit = 0xff; segment < 8 && value > limit; ++segment)
        limit = (limit << 1) | 1;
    if (segment >= 8) return (uint8_t)(0x7f ^ mask);
    return (uint8_t)(((segment << 4) | ((value >> (segment + 3)) & 0x0f)) ^ mask);
}
#endif

static void audio_task(void *arg)
{
    (void)arg;
    int16_t samples[160]; // 10 ms at 16 kHz; transmit every second sample (8 kHz).
    uint8_t encoded[160];
    uint8_t packet[GLASSES_PACKET_MAX];
    uint16_t sequence = 0;
    uint32_t session = 0;
    uint32_t dropped = 0;
    unsigned decimation_phase = 0;
    for (;;) {
        size_t bytes = 0;
        esp_err_t err = i2s_channel_read(microphone, samples, sizeof(samples), &bytes, 1000);
        if (err != ESP_OK && err != ESP_ERR_TIMEOUT) {
            ESP_LOGE(TAG, "Microphone read: %s", esp_err_to_name(err));
            vTaskDelay(pdMS_TO_TICKS(100));
            continue;
        }
        glasses_link_t link = glasses_ble_link();
        detect_wake(&link, samples, bytes / sizeof(int16_t));
        if (!link.connected || !link.audio_notify || bytes == 0) continue;
        if (session != link.session) {
            session = link.session;
            sequence = 0;
            decimation_phase = 0;
        }
        size_t length = 0;
        for (size_t i = 0; i < bytes / sizeof(int16_t); ++i) {
            // Preserve the original PCM 16 kHz -> 8 kHz decimation and codec ID.
            // Sampling mu-law at 16 kHz then decimating also keeps PDM CLK at 1.024 MHz.
            if (decimation_phase++ & 1) continue;
            int16_t sample = amplify(samples[i]);
#if CONFIG_GLASSES_CODEC_MULAW
            encoded[length++] = linear_to_mulaw(sample);
#else
            encoded[length++] = (uint16_t)sample & 0xff;
            encoded[length++] = (uint16_t)sample >> 8;
#endif
        }
        size_t capacity = link.mtu - 6; // ATT overhead (3) + original audio header (3).
        if (capacity > sizeof(packet) - 3) capacity = sizeof(packet) - 3;
#if !CONFIG_GLASSES_CODEC_MULAW
        capacity &= ~(size_t)1; // Do not split a PCM sample across notifications.
#endif
        for (size_t offset = 0; offset < length; ) {
            size_t count = length - offset;
            if (count > capacity) count = capacity;
            packet[0] = sequence & 0xff;
            packet[1] = sequence >> 8;
            packet[2] = 0;
            memcpy(packet + 3, encoded + offset, count);
            // Audio is live: drop on congestion instead of blocking microphone DMA.
            // Increment sequence on loss so the receiver can detect a gap.
            if (glasses_ble_send(GLASSES_AUDIO, &link, packet, count + 3) != ESP_OK) {
                if (++dropped % 100 == 1)
                    ESP_LOGW(TAG, "Dropped audio packets: %lu", (unsigned long)dropped);
            }
            ++sequence;
            offset += count;
        }
    }
}

void glasses_audio_start(void)
{
    i2s_chan_config_t channel = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_0, I2S_ROLE_MASTER);
    channel.dma_desc_num = 8;
    channel.dma_frame_num = 160;
    ESP_ERROR_CHECK(i2s_new_channel(&channel, NULL, &microphone));
    i2s_pdm_rx_config_t config = {
        .clk_cfg = I2S_PDM_RX_CLK_DEFAULT_CONFIG(16000),
        .slot_cfg = I2S_PDM_RX_SLOT_PCM_FMT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_MONO),
        .gpio_cfg = {
            .clk = GPIO_NUM_42,
            .din = GPIO_NUM_41,
        },
    };
    ESP_ERROR_CHECK(i2s_channel_init_pdm_rx_mode(microphone, &config));
    ESP_ERROR_CHECK(i2s_channel_enable(microphone));
    ESP_ERROR_CHECK(xTaskCreate(audio_task, "glasses_audio", 12288, NULL, 5, NULL) == pdPASS ?
                    ESP_OK : ESP_ERR_NO_MEM);
    ESP_LOGI(TAG, "PDM CLK=42 DIN=41; BLE output 8 kHz, gain=%d", CONFIG_GLASSES_AUDIO_GAIN);
}

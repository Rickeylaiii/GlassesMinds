#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"
#include "freertos/FreeRTOS.h"

#define GLASSES_PACKET_MAX 244
typedef enum { GLASSES_AUDIO, GLASSES_PHOTO, GLASSES_BATTERY, GLASSES_VIDEO, GLASSES_WAKE, GLASSES_STREAM_COUNT } glasses_stream_t;
typedef struct {
    uint32_t session;
    uint32_t photo_subscription;
    uint32_t video_subscription;
    uint32_t wake_subscription;
    bool wake_notify;
    bool video_notify;
    uint16_t mtu;
    bool connected;
    bool audio_notify;
    bool photo_notify;
    bool battery_notify;
} glasses_link_t;
typedef struct {
    uint32_t session;
    uint32_t photo_subscription;
    uint8_t value;
} glasses_photo_command_t;

bool glasses_wake_init(void);
void glasses_ble_init(bool wake_available);
glasses_link_t glasses_ble_link(void);
// Non-blocking: ESP_ERR_TIMEOUT means the bounded TX queue is full.
esp_err_t glasses_ble_send(glasses_stream_t stream, const glasses_link_t *link,
                           const void *data, size_t len);
bool glasses_ble_photo_command(glasses_photo_command_t *command, TickType_t wait);
void glasses_camera_start(void);
void glasses_audio_start(void);

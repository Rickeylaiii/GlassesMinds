#include "glasses_ble.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_psram.h"
#include "nvs_flash.h"

void app_main(void)
{
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);
    ESP_LOGI("glasses", "GlassesMinds on XIAO ESP32S3 Sense; PSRAM: %u bytes",
             (unsigned)esp_psram_get_size());
    const bool wake_available = glasses_wake_init();
    glasses_ble_init(wake_available);
    glasses_audio_start();
    glasses_camera_start();
}

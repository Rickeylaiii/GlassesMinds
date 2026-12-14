idf_component_register(SRCS "app_main.c" "glasses_ble.c" "glasses_camera.c" "glasses_audio.c"
    INCLUDE_DIRS "."
    PRIV_REQUIRES bt nvs_flash esp_driver_i2s esp_driver_gpio esp_timer esp_psram)

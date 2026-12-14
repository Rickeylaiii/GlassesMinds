#include "glasses_ble.h"
#include <assert.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"
#include "sdkconfig.h"

static const char *TAG = "glasses_ble";
// NimBLE stores UUID bytes in little-endian order.
#define GLASSES_UUID(n) BLE_UUID128_INIT(0x14,0x12,0x8a,0x76,0x04,0xd1,0x6c,0x4f,0x7e,0x53,0xf2,0xe8,n,0x00,0xb1,0x19)
static const ble_uuid128_t service_uuid = GLASSES_UUID(0);
static const ble_uuid128_t audio_uuid = GLASSES_UUID(1);
static const ble_uuid128_t codec_uuid = GLASSES_UUID(2);
static const ble_uuid128_t photo_uuid = GLASSES_UUID(5);
static const ble_uuid128_t control_uuid = GLASSES_UUID(6);
static const ble_uuid128_t video_uuid = GLASSES_UUID(7);
static const ble_uuid128_t wake_uuid = GLASSES_UUID(8);
static uint16_t handles[GLASSES_STREAM_COUNT];
static uint16_t connection = BLE_HS_CONN_HANDLE_NONE;
static uint8_t own_addr_type;
static portMUX_TYPE state_lock = portMUX_INITIALIZER_UNLOCKED;
static glasses_link_t state = {.mtu = 23};
static QueueHandle_t tx_queue, command_queue;
static struct ble_npl_callout tx_timer;
static int64_t last_battery;
static uint8_t last_value[GLASSES_STREAM_COUNT][GLASSES_PACKET_MAX];
static uint16_t last_length[GLASSES_STREAM_COUNT];

typedef struct {
    glasses_stream_t stream;
    uint32_t session;
    uint32_t photo_subscription;
    uint16_t len;
    uint32_t video_subscription;
    uint32_t wake_subscription;
    int64_t queued_at;
    uint8_t data[GLASSES_PACKET_MAX];
} tx_packet_t;

glasses_link_t glasses_ble_link(void)
{
    portENTER_CRITICAL(&state_lock);
    glasses_link_t link = state;
    portEXIT_CRITICAL(&state_lock);
    return link;
}

static bool subscribed(glasses_stream_t stream, const glasses_link_t *link)
{
    return link->connected && (stream == GLASSES_AUDIO ? link->audio_notify :
           stream == GLASSES_WAKE ? link->wake_notify :
           stream == GLASSES_VIDEO ? link->video_notify :
           stream == GLASSES_PHOTO ? link->photo_notify : link->battery_notify);
}

esp_err_t glasses_ble_send(glasses_stream_t stream, const glasses_link_t *link,
                           const void *data, size_t len)
{
    if (stream >= GLASSES_STREAM_COUNT || !data || len == 0 || len > GLASSES_PACKET_MAX ||
        len + 3 > link->mtu) {
        return ESP_ERR_INVALID_ARG;
    }
    glasses_link_t current = glasses_ble_link();
    if (current.session != link->session || !subscribed(stream, &current) ||
        (stream == GLASSES_WAKE && current.wake_subscription != link->wake_subscription) ||
        (stream == GLASSES_VIDEO && current.video_subscription != link->video_subscription) ||
        (stream == GLASSES_PHOTO && current.photo_subscription != link->photo_subscription)) {
        return ESP_ERR_INVALID_STATE;
    }
    tx_packet_t packet = {
        .stream = stream, .session = link->session,
        .photo_subscription = link->photo_subscription, .len = len,
        .wake_subscription = link->wake_subscription,
        .video_subscription = link->video_subscription, .queued_at = esp_timer_get_time(),
    };
    memcpy(packet.data, data, len);
    return xQueueSend(tx_queue, &packet, 0) == pdTRUE ? ESP_OK : ESP_ERR_TIMEOUT;
}

bool glasses_ble_photo_command(glasses_photo_command_t *command, TickType_t wait)
{
    return xQueueReceive(command_queue, command, wait) == pdTRUE;
}

static int access_stream(uint16_t conn, uint16_t attr,
                         struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn; (void)attr;
    unsigned stream = (uintptr_t)arg;
    return os_mbuf_append(ctxt->om, last_value[stream], last_length[stream]) == 0 ?
           0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

static int access_codec(uint16_t conn, uint16_t attr,
                        struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn; (void)attr; (void)arg;
#if CONFIG_GLASSES_CODEC_MULAW
    const uint8_t codec = 11;
#else
    const uint8_t codec = 1;
#endif
    return os_mbuf_append(ctxt->om, &codec, 1) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

static int access_string(uint16_t conn, uint16_t attr,
                         struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn; (void)attr;
    return os_mbuf_append(ctxt->om, arg, strlen(arg)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

static int access_control(uint16_t conn, uint16_t attr,
                          struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn; (void)attr; (void)arg;
    if (OS_MBUF_PKTLEN(ctxt->om) != 1) {
        return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    }
    glasses_link_t link = glasses_ble_link();
    glasses_photo_command_t command = {
        .session = link.session, .photo_subscription = link.photo_subscription,
    };
    if (ble_hs_mbuf_to_flat(ctxt->om, &command.value, 1, NULL) != 0) {
        return BLE_ATT_ERR_UNLIKELY;
    }
    if (command.value >= 2 && command.value <= 4) {
        return BLE_ATT_ERR_VALUE_NOT_ALLOWED;
    }
    // A stop command is allowed before subscription; captures require notifications.
    if (command.value && (!link.photo_notify || link.video_notify)) {
        return BLE_ATT_ERR_UNLIKELY;
    }
    return xQueueSend(command_queue, &command, 0) == pdTRUE ?
           0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

static struct ble_gatt_chr_def glasses_characteristics[] = {
        {.uuid = &audio_uuid.u, .access_cb = access_stream, .arg = (void *)GLASSES_AUDIO,
         .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY, .val_handle = &handles[GLASSES_AUDIO]},
        {.uuid = &codec_uuid.u, .access_cb = access_codec, .flags = BLE_GATT_CHR_F_READ},
        {.uuid = &photo_uuid.u, .access_cb = access_stream, .arg = (void *)GLASSES_PHOTO,
         .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY, .val_handle = &handles[GLASSES_PHOTO]},
        {.uuid = &video_uuid.u, .access_cb = access_stream, .arg = (void *)GLASSES_VIDEO,
         .flags = BLE_GATT_CHR_F_NOTIFY, .val_handle = &handles[GLASSES_VIDEO]},
        {.uuid = &control_uuid.u, .access_cb = access_control, .flags = BLE_GATT_CHR_F_WRITE},
        {.uuid = &wake_uuid.u, .access_cb = access_stream, .arg = (void *)GLASSES_WAKE,
         .flags = BLE_GATT_CHR_F_NOTIFY, .val_handle = &handles[GLASSES_WAKE]},
        {0},
};

static const struct ble_gatt_svc_def services[] = {
    {.type = BLE_GATT_SVC_TYPE_PRIMARY, .uuid = &service_uuid.u,
     .characteristics = glasses_characteristics},
    {.type = BLE_GATT_SVC_TYPE_PRIMARY, .uuid = BLE_UUID16_DECLARE(0x180a),
     .characteristics = (struct ble_gatt_chr_def[]) {
        {.uuid = BLE_UUID16_DECLARE(0x2a29), .access_cb = access_string,
         .arg = "Based Hardware", .flags = BLE_GATT_CHR_F_READ},
        {.uuid = BLE_UUID16_DECLARE(0x2a24), .access_cb = access_string,
         .arg = "OpenGlass", .flags = BLE_GATT_CHR_F_READ},
        {.uuid = BLE_UUID16_DECLARE(0x2a26), .access_cb = access_string,
         .arg = "1.0.1-idf", .flags = BLE_GATT_CHR_F_READ},
        {.uuid = BLE_UUID16_DECLARE(0x2a27), .access_cb = access_string,
         .arg = "Seeed Xiao ESP32S3 Sense", .flags = BLE_GATT_CHR_F_READ},
        {0},
     }},
    {.type = BLE_GATT_SVC_TYPE_PRIMARY, .uuid = BLE_UUID16_DECLARE(0x180f),
     .characteristics = (struct ble_gatt_chr_def[]) {
        {.uuid = BLE_UUID16_DECLARE(0x2a19), .access_cb = access_stream, .arg = (void *)GLASSES_BATTERY,
         .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY, .val_handle = &handles[GLASSES_BATTERY]},
        {0},
     }},
    {0},
};

static int gap_event(struct ble_gap_event *event, void *arg);

static void advertise(void)
{
    // Flags + 128-bit UUID = 21 bytes; name and auxiliary UUIDs go in scan response.
    struct ble_hs_adv_fields fields = {
        .flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP,
        .uuids128 = (ble_uuid128_t *)&service_uuid,
        .num_uuids128 = 1, .uuids128_is_complete = 1,
    };
    ble_uuid16_t auxiliary[] = {BLE_UUID16_INIT(0x180a), BLE_UUID16_INIT(0x180f)};
    struct ble_hs_adv_fields response = {
        .name = (uint8_t *)"OpenGlass", .name_len = 9, .name_is_complete = 1,
        .uuids16 = auxiliary, .num_uuids16 = 2, .uuids16_is_complete = 1,
    };
    struct ble_gap_adv_params params = {
        .conn_mode = BLE_GAP_CONN_MODE_UND, .disc_mode = BLE_GAP_DISC_MODE_GEN,
    };
    int rc = ble_gap_adv_set_fields(&fields);
    if (!rc) rc = ble_gap_adv_rsp_set_fields(&response);
    if (!rc) rc = ble_gap_adv_start(own_addr_type, NULL, BLE_HS_FOREVER, &params, gap_event, NULL);
    if (rc) ESP_LOGE(TAG, "Advertising failed: %d", rc);
    else ESP_LOGI(TAG, "Advertising as OpenGlass");
}

static void clear_link(void)
{
    connection = BLE_HS_CONN_HANDLE_NONE;
    portENTER_CRITICAL(&state_lock);
    uint32_t next_session = state.session + 1;
    state = (glasses_link_t){.session = next_session, .mtu = 23};
    portEXIT_CRITICAL(&state_lock);
    xQueueReset(tx_queue);
    xQueueReset(command_queue);
    last_length[GLASSES_AUDIO] = last_length[GLASSES_PHOTO] = 0;
}

static int gap_event(struct ble_gap_event *event, void *arg)
{
    (void)arg;
    switch (event->type) {
    case BLE_GAP_EVENT_CONNECT:
        if (event->connect.status != 0) {
            advertise();
            break;
        }
        clear_link();
        connection = event->connect.conn_handle;
        portENTER_CRITICAL(&state_lock);
        state.connected = true;
        portEXIT_CRITICAL(&state_lock);
        ESP_LOGI(TAG, "Connected, handle=%u", connection);
        // 15-30 ms preferred connection interval. A central may decline this request.
        struct ble_gap_upd_params params = {
            .itvl_min = 12, .itvl_max = 24, .latency = 0, .supervision_timeout = 400,
        };
        int rc = ble_gap_update_params(connection, &params);
        if (rc) ESP_LOGW(TAG, "Connection parameter request: %d", rc);
        rc = ble_gattc_exchange_mtu(connection, NULL, NULL);
        if (rc) ESP_LOGW(TAG, "MTU request: %d; using negotiated/default MTU", rc);
        break;
    case BLE_GAP_EVENT_DISCONNECT:
        ESP_LOGI(TAG, "Disconnected, reason=%d", event->disconnect.reason);
        clear_link();
        advertise();
        break;
    case BLE_GAP_EVENT_ADV_COMPLETE:
        advertise();
        break;
    case BLE_GAP_EVENT_MTU:
        portENTER_CRITICAL(&state_lock);
        state.mtu = event->mtu.value;
        portEXIT_CRITICAL(&state_lock);
        ESP_LOGI(TAG, "ATT MTU=%u", event->mtu.value);
        break;
    case BLE_GAP_EVENT_SUBSCRIBE:
        portENTER_CRITICAL(&state_lock);
        if (event->subscribe.attr_handle == handles[GLASSES_AUDIO])
            state.audio_notify = event->subscribe.cur_notify;
        if (event->subscribe.attr_handle == handles[GLASSES_WAKE]) {
            state.wake_notify = event->subscribe.cur_notify;
            ++state.wake_subscription;
        }
        if (event->subscribe.attr_handle == handles[GLASSES_PHOTO]) {
            state.photo_notify = event->subscribe.cur_notify;
            state.photo_subscription++;
        }
        if (event->subscribe.attr_handle == handles[GLASSES_VIDEO]) {
            state.video_notify = event->subscribe.cur_notify;
            ++state.video_subscription;
        }
        if (event->subscribe.attr_handle == handles[GLASSES_BATTERY])
            state.battery_notify = event->subscribe.cur_notify;
        portEXIT_CRITICAL(&state_lock);
        if (event->subscribe.attr_handle == handles[GLASSES_VIDEO]) {
            // Wake an idle camera worker; the subscription state is authoritative.
            const glasses_photo_command_t wake = {.value = 2};
            xQueueSend(command_queue, &wake, 0);
        }
        break;
    default:
        break;
    }
    return 0;
}

// Executed on the NimBLE host, serially with disconnect/subscribe callbacks.
// Producers never call the BLE stack, so old frames cannot cross into a new connection.
static void drain_tx(struct ble_npl_event *event)
{
    (void)event;
    tx_packet_t packet;
    glasses_link_t link = glasses_ble_link();
    for (unsigned i = 0; i < 8 && xQueuePeek(tx_queue, &packet, 0) == pdTRUE; ++i) {
        if (packet.session != link.session || !subscribed(packet.stream, &link) ||
            (packet.stream == GLASSES_WAKE && packet.wake_subscription != link.wake_subscription) ||
            (packet.stream == GLASSES_VIDEO && packet.video_subscription != link.video_subscription) ||
            (packet.stream == GLASSES_PHOTO && packet.photo_subscription != link.photo_subscription)) {
            xQueueReceive(tx_queue, &packet, 0);
            continue;
        }
        // Never emit a photo end marker after a lost data packet. Disconnect on
        // a stalled link so the client discards the partial image and can reconnect.
        if (esp_timer_get_time() - packet.queued_at > 4000000) {
            ESP_LOGW(TAG, "TX stalled; terminating connection");
            ble_gap_terminate(connection, BLE_ERR_REM_USER_CONN_TERM);
            break;
        }
        struct os_mbuf *om = ble_hs_mbuf_from_flat(packet.data, packet.len);
        if (!om) break;
        int rc = ble_gatts_notify_custom(connection, handles[packet.stream], om);
        // notify_custom consumes om even when it fails.
        if (rc == BLE_HS_ENOMEM || rc == BLE_HS_EAGAIN || rc == BLE_HS_EBUSY) break;
        if (rc) {
            ESP_LOGW(TAG, "Notification failed: %d; terminating connection", rc);
            ble_gap_terminate(connection, BLE_ERR_REM_USER_CONN_TERM);
            break;
        }
        memcpy(last_value[packet.stream], packet.data, packet.len);
        last_length[packet.stream] = packet.len;
        xQueueReceive(tx_queue, &packet, 0);
    }
    int64_t now = esp_timer_get_time();
    if (now - last_battery >= 60000000) {
        const uint8_t battery = 100; // Original firmware placeholder, not a measurement.
        glasses_ble_send(GLASSES_BATTERY, &link, &battery, 1);
        last_battery = now;
    }
    ble_npl_callout_reset(&tx_timer, ble_npl_time_ms_to_ticks32(5));
}

static void on_sync(void)
{
    int rc = ble_hs_util_ensure_addr(0);
    if (!rc) rc = ble_hs_id_infer_auto(0, &own_addr_type);
    if (rc) {
        ESP_LOGE(TAG, "BLE address initialization failed: %d", rc);
        return;
    }
    advertise();
    ble_npl_callout_reset(&tx_timer, ble_npl_time_ms_to_ticks32(5));
}

static void on_reset(int reason)
{
    ESP_LOGW(TAG, "BLE host reset: %d", reason);
    ble_npl_callout_stop(&tx_timer);
    clear_link();
}

static void host_task(void *arg)
{
    (void)arg;
    nimble_port_run();
    nimble_port_freertos_deinit();
}

void glasses_ble_init(bool wake_available)
{
    if (!wake_available) {
        for (struct ble_gatt_chr_def *chr = glasses_characteristics; chr->uuid; ++chr) {
            if (chr->uuid == &wake_uuid.u) { chr->uuid = NULL; break; }
        }
    }
    tx_queue = xQueueCreate(32, sizeof(tx_packet_t));
    command_queue = xQueueCreate(8, sizeof(glasses_photo_command_t));
    ESP_ERROR_CHECK(tx_queue && command_queue ? ESP_OK : ESP_ERR_NO_MEM);
    last_value[GLASSES_BATTERY][0] = 100;
    last_length[GLASSES_BATTERY] = 1;
    ESP_ERROR_CHECK(nimble_port_init());
    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.reset_cb = on_reset;
    ble_svc_gap_init();
    ble_svc_gatt_init();
    int rc = ble_gatts_count_cfg(services);
    if (!rc) rc = ble_gatts_add_svcs(services);
    if (!rc) rc = ble_svc_gap_device_name_set("OpenGlass");
    ESP_ERROR_CHECK(rc == 0 ? ESP_OK : ESP_FAIL);
    ble_npl_callout_init(&tx_timer, nimble_port_get_dflt_eventq(), drain_tx, NULL);
    nimble_port_freertos_init(host_task);
}

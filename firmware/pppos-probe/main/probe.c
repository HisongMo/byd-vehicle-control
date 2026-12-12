#include "sdkconfig.h"

#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "local_ota.h"

#if CONFIG_QCBY_ENABLE_4G_MODEM
#include <inttypes.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include "driver/gpio.h"
#include "driver/uart.h"
#include "esp_crt_bundle.h"
#include "esp_http_client.h"
#include "esp_netif_ppp.h"
#include "esp_netif_sntp.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/task.h"
#endif

#include "ble_proximity.h"
#include "event_log.h"
#include "local_admin.h"
#include "local_wifi.h"
#include "usb_provision.h"
#include "vehicle_status.h"

static const char *const TAG = "pppos_probe";

#if CONFIG_QCBY_ENABLE_4G_MODEM
#define STARTUP_FORMAT "启动完成 (分区 %s, %s)"
#define MODEM_UART UART_NUM_1
#define MODEM_TX GPIO_NUM_3
#define MODEM_RX GPIO_NUM_4
#define MODEM_ENABLE GPIO_NUM_5
#define MODEM_POWER_OFF_MS 1200
#define PPP_GOT_IP BIT0
#define PPP_LOST_IP BIT1
#define PPP_DEAD BIT2
#define PPP_TEST_DROP BIT3

#if !CONFIG_QCBY_VEHICLE_STATUS
#define GATEWAY_BASE_URL CONFIG_QCBY_GATEWAY_URL
static const char *const HEALTH_URL = GATEWAY_BASE_URL "/healthz";
#endif

typedef struct {
    esp_netif_t *netif;
    EventGroupHandle_t events;
    TaskHandle_t reader;
    TaskHandle_t owner;
} ppp_link_t;

static bool modem_at(const char *command, const char *success, int timeout_ms,
                     const char *response_prefix, char *response, size_t response_size)
{
    char line[128];
    size_t used = 0;
    int64_t deadline = esp_timer_get_time() + (int64_t)timeout_ms * 1000;
    if (response) {
        response[0] = '\0';
    }
    uart_write_bytes(MODEM_UART, command, strlen(command));
    uart_write_bytes(MODEM_UART, "\r", 1);

    // Read exactly through the terminating CONNECT line so the first PPP frame
    // stays in the UART ring buffer for the network input task.
    while (esp_timer_get_time() < deadline) {
        char c;
        if (uart_read_bytes(MODEM_UART, &c, 1, pdMS_TO_TICKS(50)) != 1) {
            continue;
        }
        if (c == '\r') {
            continue;
        }
        if (c != '\n') {
            if (used < sizeof(line) - 1) {
                line[used++] = c;
            }
            continue;
        }
        line[used] = '\0';
        if (response && strncmp(line, response_prefix, strlen(response_prefix)) == 0) {
            strlcpy(response, line, response_size);
        }
        if (strcmp(line, success) == 0 ||
                (strcmp(success, "CONNECT") == 0 && strncmp(line, "CONNECT ", 8) == 0)) {
            return true;
        }
        if (strcmp(line, "ERROR") == 0 || strcmp(line, "NO CARRIER") == 0 ||
                strncmp(line, "+CME ERROR:", 11) == 0) {
            if (strcmp(success, "CONNECT") == 0) {
                ESP_LOGW(TAG, "Modem dial response: %s", line);
            }
            return false;
        }
        used = 0;
    }
    return false;
}

static void power_cycle_modem(void)
{
    ESP_ERROR_CHECK(gpio_set_level(MODEM_ENABLE, 0));
    vTaskDelay(pdMS_TO_TICKS(MODEM_POWER_OFF_MS));
    ESP_ERROR_CHECK(uart_flush_input(MODEM_UART));
    ESP_ERROR_CHECK(gpio_set_level(MODEM_ENABLE, 1));
}

static void init_modem(void)
{
    const uart_config_t uart_config = {
        .baud_rate = 115200,
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };
    ESP_ERROR_CHECK(uart_param_config(MODEM_UART, &uart_config));
    ESP_ERROR_CHECK(uart_set_pin(MODEM_UART, MODEM_TX, MODEM_RX,
                                UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));
    ESP_ERROR_CHECK(uart_driver_install(MODEM_UART, 8192, 0, 0, NULL, 0));
    // Start with a clean modem after OTA, which can reset only the ESP32.
    ESP_ERROR_CHECK(gpio_set_level(MODEM_ENABLE, 0));
    ESP_ERROR_CHECK(gpio_set_direction(MODEM_ENABLE, GPIO_MODE_OUTPUT));
    power_cycle_modem();
}

static bool wait_for_at(void)
{
    for (int i = 0; i < 20; i++) {
        if (modem_at("AT", "OK", 750, NULL, NULL, 0)) {
            ESP_LOGI(TAG, "MODEM_AT_OK");
            return true;
        }
        vTaskDelay(pdMS_TO_TICKS(250));
    }
    ESP_LOGE(TAG, "Modem did not answer AT");
    return false;
}

static bool wait_for_registration(void)
{
    char response[128];
    if (!wait_for_at()) {
        return false;
    }
    if (modem_at("AT+CGATT?", "OK", 1000, "+CGATT:", response, sizeof(response)) &&
            strcmp(response, "+CGATT: 1") == 0) {
        // A warm OTA reboot can leave the factory firmware's PDP session active.
        ESP_LOGI(TAG, "Restarting already attached modem before dialing PPP");
        modem_at("AT+CFUN=1,1", "OK", 6000, NULL, NULL, 0);
        vTaskDelay(pdMS_TO_TICKS(5000));
        if (!wait_for_at()) {
            return false;
        }
    }
    for (int i = 0; i < 30; i++) {
        int mode;
        int status;
        if (modem_at("AT+CEREG?", "OK", 1000, "+CEREG:", response, sizeof(response)) &&
                sscanf(response, "+CEREG: %d,%d", &mode, &status) == 2 &&
                (status == 1 || status == 5) &&
                modem_at("AT+CGATT?", "OK", 1000, "+CGATT:", response, sizeof(response)) &&
                strcmp(response, "+CGATT: 1") == 0) {
            ESP_LOGI(TAG, "LTE_REGISTERED");
            return true;
        }
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
    ESP_LOGE(TAG, "Modem did not register and attach to LTE");
    return false;
}

static esp_err_t ppp_transmit(void *handle, void *buffer, size_t len)
{
    ppp_link_t *link = handle;
    if (xEventGroupGetBits(link->events) & PPP_TEST_DROP) {
        // Mimic a silent interruption for the USB bench test.
        return ESP_OK;
    }
    return uart_write_bytes(MODEM_UART, buffer, len) == (int)len ? ESP_OK : ESP_FAIL;
}

static void ppp_read(void *arg)
{
    ppp_link_t *link = arg;
    uint8_t buffer[1024];
    while (!ulTaskNotifyTake(pdTRUE, 0)) {
        int size = uart_read_bytes(MODEM_UART, buffer, sizeof(buffer), pdMS_TO_TICKS(100));
        if (size > 0 && !(xEventGroupGetBits(link->events) & PPP_TEST_DROP)) {
            esp_netif_receive(link->netif, buffer, size, NULL);
        }
    }
    xTaskNotifyGive(link->owner);
    vTaskDelete(NULL);
}

static void ppp_ip_event(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    EventGroupHandle_t events = arg;
    if (id == IP_EVENT_PPP_GOT_IP) {
        xEventGroupSetBits(events, PPP_GOT_IP);
    } else if (id == IP_EVENT_PPP_LOST_IP) {
        xEventGroupSetBits(events, PPP_LOST_IP);
    }
}

static void ppp_status(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    EventGroupHandle_t events = arg;
    if (id == NETIF_PPP_PHASE_DEAD || id == NETIF_PPP_CONNECT_FAILED) {
        xEventGroupSetBits(events, PPP_DEAD);
    } else if (id > NETIF_PPP_ERRORNONE && id < NETIF_PP_PHASE_OFFSET) {
        xEventGroupSetBits(events, PPP_LOST_IP);
    }
    ESP_LOGI(TAG, "PPP state event %" PRId32, id);
}

static void init_ppp(ppp_link_t *link)
{
    link->events = xEventGroupCreate();
    link->owner = xTaskGetCurrentTaskHandle();
    configASSERT(link->events);
    const esp_netif_config_t config = ESP_NETIF_DEFAULT_PPP();
    esp_netif_t *netif = esp_netif_new(&config);
    configASSERT(netif);
    link->netif = netif;
    const esp_netif_driver_ifconfig_t driver = {
        .handle = link,
        .transmit = ppp_transmit,
    };
    ESP_ERROR_CHECK(esp_netif_set_driver_config(netif, &driver));
    // The ML307A can request PAP even when the SIM APN has no login credentials.
    ESP_ERROR_CHECK(esp_netif_ppp_set_auth(netif, NETIF_PPP_AUTHTYPE_PAP, "", ""));
    esp_netif_ppp_config_t ppp_config = {
        .ppp_phase_event_enabled = true,
        .ppp_error_event_enabled = true,
    };
    ESP_ERROR_CHECK(esp_netif_ppp_set_params(netif, &ppp_config));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_PPP_GOT_IP,
                                              ppp_ip_event, link->events));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_PPP_LOST_IP,
                                              ppp_ip_event, link->events));
    ESP_ERROR_CHECK(esp_event_handler_register(NETIF_PPP_STATUS, ESP_EVENT_ANY_ID,
                                              ppp_status, link->events));
}

static bool connect_ppp(ppp_link_t *link)
{
    if (!modem_at("AT+CGDATA=\"PPP\",1", "CONNECT", 20000, NULL, NULL, 0)) {
        ESP_LOGE(TAG, "ML307A did not enter PPP data mode");
        return false;
    }
    ESP_LOGI(TAG, "MODEM_PPP_CONNECT");

    xEventGroupClearBits(link->events, PPP_GOT_IP | PPP_LOST_IP | PPP_DEAD | PPP_TEST_DROP);
    if (xTaskCreate(ppp_read, "ppp_rx", 3072, link, 8, &link->reader) != pdPASS) {
        ESP_LOGE(TAG, "Could not start PPP UART reader");
        return false;
    }
    esp_netif_action_start(link->netif, NULL, 0, NULL);
    EventBits_t bits = xEventGroupWaitBits(link->events, PPP_GOT_IP | PPP_LOST_IP | PPP_DEAD, pdFALSE,
                                           pdFALSE, pdMS_TO_TICKS(45000));
    if (!(bits & PPP_GOT_IP) || (bits & (PPP_LOST_IP | PPP_DEAD))) {
        ESP_LOGE(TAG, "PPP failed to acquire IPv4");
        return false;
    }
    ESP_ERROR_CHECK(esp_netif_set_default_netif(link->netif));
    ESP_LOGI(TAG, "PPP_IPV4_READY");
    return true;
}

static bool sync_clock(void)
{
    const esp_sntp_config_t config = ESP_NETIF_SNTP_DEFAULT_CONFIG_MULTIPLE(
        3, ESP_SNTP_SERVER_LIST("ntp.aliyun.com", "ntp.tencent.com", "pool.ntp.org"));
    esp_err_t err = esp_netif_sntp_init(&config);
    if (err == ESP_OK) {
        err = esp_netif_sntp_sync_wait(pdMS_TO_TICKS(25000));
        esp_netif_sntp_deinit();
    }
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Could not synchronize clock: %s", esp_err_to_name(err));
        return false;
    }
    time_t now = time(NULL);
    struct tm utc = {0};
    char date[24];
    gmtime_r(&now, &utc);
    strftime(date, sizeof(date), "%Y-%m-%dT%H:%M:%SZ", &utc);
    ESP_LOGI(TAG, "CLOCK_SYNCED %s", date);
    return true;
}

#if CONFIG_QCBY_VEHICLE_STATUS
static void close_ppp(ppp_link_t *link)
{
    vehicle_gateway_reset();
    if (!link->reader) {
        return;
    }
    xEventGroupClearBits(link->events, PPP_TEST_DROP);
    esp_netif_action_stop(link->netif, NULL, 0, NULL);
    bool dead = (xEventGroupWaitBits(link->events, PPP_DEAD, pdFALSE, pdFALSE,
                                     pdMS_TO_TICKS(16000)) & PPP_DEAD) != 0;
    xTaskNotifyGive(link->reader);
    bool reader_stopped = ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(2000)) != 0;
    if (!dead || !reader_stopped) {
        ESP_LOGE(TAG, "PPP shutdown timed out (dead=%d, rx_stopped=%d)", dead, reader_stopped);
        // A stuck reader may still own UART or netif state. Reinitialize both before any redial.
        esp_restart();
    }
    link->reader = NULL;
}

static int status_session(ppp_link_t *link)
{
    unsigned transport_failures = 0;
    bool auth_rejected = false;
    // Perform one initial check after PPP comes online to validate the token;
    // thereafter only query the gateway on demand (manual refresh, token change, or control).
    bool poll_requested = true;
    static const char *const results[] = {
        [STATUS_FRESH] = "fresh",
        [STATUS_STALE] = "stale",
        [STATUS_UNAVAILABLE] = "unavailable",
        [STATUS_AUTH_REJECTED] = "auth_rejected",
        [STATUS_TRANSPORT_ERROR] = "transport_error",
    };
    for (;;) {
        if (xEventGroupGetBits(link->events) & (PPP_LOST_IP | PPP_DEAD)) {
            return 'r';
        }
        if (vehicle_apply_web_token()) {
            auth_rejected = false;
            transport_failures = 0;
            poll_requested = vehicle_has_token();
        }
        if (local_admin_take_refresh()) {
            poll_requested = true;
        }
        bool can_use_gateway = vehicle_has_token() && !auth_rejected;
        bool control_active = vehicle_control_service(link->netif);
        if (vehicle_control_take_reconnect()) {
            return 'r';
        }
        if (can_use_gateway && !control_active && poll_requested) {
            poll_requested = false;
            local_admin_result("refreshing");
            vehicle_poll_result_t result = vehicle_poll(link->netif);
            local_admin_result(results[result]);
            auth_rejected = result == STATUS_AUTH_REJECTED;
            transport_failures = result == STATUS_TRANSPORT_ERROR ? transport_failures + 1 : 0;
            if (transport_failures >= 2) {
                return 'r';
            }
        }
        local_admin_wait_work(100);
        int command = vehicle_console_command(0);
        if (command == 'd') {
            xEventGroupSetBits(link->events, PPP_TEST_DROP);
            ESP_LOGI(TAG, "TEST_PPP_TRAFFIC_INTERRUPTED");
        }
        if (command == 'q') {
            return command;
        }
        if (command == 'p') {
            poll_requested = true;
        }
        if (command == 'w') {
            local_wifi_toggle_radio("串口命令");
        }
    }
}

static void run_vehicle_status(ppp_link_t *link)
{
    for (;;) {
        vehicle_apply_web_token();
        if (!vehicle_has_token()) {
            local_admin_network("waiting_token");
            vehicle_wait_for_token();
        }
        local_admin_network("registering");
        bool connected = wait_for_registration();
        if (connected) {
            local_admin_network("dialing");
            connected = connect_ppp(link);
        }
        if (connected) {
            local_admin_network("syncing_clock");
            connected = sync_clock();
        }
        if (connected) {
            vehicle_control_set_cloud_online(true);
            local_admin_network("online");
            event_log_add_critical("4g", 'I', "4G PPP 已上线并完成网络校时");
            vehicle_console_set_shortcuts(true);
            int command = status_session(link);
            vehicle_console_set_shortcuts(false);
            vehicle_control_set_cloud_online(false);
            local_admin_network(command == 'q' ? "stopped" : "reconnecting");
            if (command != 'q') {
                event_log_add_critical("4g", 'W', "4G 链路断开或请求失败，准备重连");
            }
            close_ppp(link);
            if (command == 'q') {
                vehicle_clear_token();
                ESP_ERROR_CHECK(gpio_set_level(MODEM_ENABLE, 0));
                ESP_LOGI(TAG, "VEHICLE_STATUS_STOPPED");
                return;
            }
        } else {
            close_ppp(link);
        }
        local_admin_network("reconnecting");
        ESP_LOGI(TAG, "PPP_RECONNECT");
        vTaskDelay(pdMS_TO_TICKS(3000));
        power_cycle_modem();
    }
}
#else
typedef struct {
    char buffer[32];
    size_t length;
    bool overflow;
} health_body_t;

static esp_err_t collect_response(esp_http_client_event_t *event)
{
    health_body_t *body = event->user_data;
    if (event->event_id == HTTP_EVENT_ON_DATA) {
        if (body->length + event->data_len >= sizeof(body->buffer)) {
            body->overflow = true;
        } else {
            memcpy(body->buffer + body->length, event->data, event->data_len);
            body->length += event->data_len;
        }
    }
    return ESP_OK;
}

static bool check_gateway(void)
{
    health_body_t body = {0};
    const esp_http_client_config_t config = {
        .url = HEALTH_URL,
        .timeout_ms = 12000,
        .crt_bundle_attach = esp_crt_bundle_attach,
        .disable_auto_redirect = true,
        .event_handler = collect_response,
        .user_data = &body,
    };
    esp_http_client_handle_t client = esp_http_client_init(&config);
    if (!client) {
        ESP_LOGE(TAG, "Could not initialize HTTPS client");
        return false;
    }
    esp_err_t err = esp_http_client_perform(client);
    int status = esp_http_client_get_status_code(client);
    esp_http_client_cleanup(client);
    if (err == ESP_OK && status == 200 && !body.overflow && body.length == 11 &&
            memcmp(body.buffer, "{\"ok\":true}", 11) == 0) {
        ESP_LOGI(TAG, "HTTPS_HEALTH_OK status=200 body={\"ok\":true}");
        return true;
    }
    ESP_LOGE(TAG, "HTTPS health check failed: %s status=%d bytes=%u",
             esp_err_to_name(err), status, (unsigned)body.length);
    return false;
}
#endif
#else
#define STARTUP_FORMAT "启动完成 (分区 %s, 纯蓝牙模式, %s)"
#endif

static const char *reset_reason_label(esp_reset_reason_t reason)
{
    switch (reason) {
    case ESP_RST_POWERON: return "上电启动";
    case ESP_RST_EXT: return "外部复位";
    case ESP_RST_SW: return "软件重启";
    case ESP_RST_PANIC: return "异常崩溃重启";
    case ESP_RST_INT_WDT:
    case ESP_RST_TASK_WDT:
    case ESP_RST_WDT: return "看门狗复位";
    case ESP_RST_BROWNOUT: return "欠压重启(供电不足)";
    case ESP_RST_USB: return "USB 复位";
    default: return "其他重启";
    }
}

void app_main(void)
{
#if CONFIG_QCBY_ENABLE_4G_MODEM
    ESP_LOGI(TAG, "PROBE_START ESP32-C3 + ML307A (USB console, cellular only)");
#else
    ESP_LOGI(TAG, "PROBE_START %s (BLE + Wi-Fi, no modem)", CONFIG_IDF_TARGET);
#endif
#if CONFIG_QCBY_VEHICLE_STATUS
    event_log_init();
    vehicle_console_init();
#if CONFIG_QCBY_ENABLE_4G_MODEM
    vehicle_parser_self_check();
#endif
    ESP_ERROR_CHECK(ble_proximity_self_check() ? ESP_OK : ESP_ERR_INVALID_STATE);
    ESP_LOGI(TAG, "BLE_PROXIMITY_CHECKS_OK");
#endif
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
#if CONFIG_QCBY_ENABLE_4G_MODEM
    static ppp_link_t link;
    init_ppp(&link);
#endif
#if CONFIG_QCBY_VEHICLE_STATUS
    local_admin_start();
#if CONFIG_QCBY_ENABLE_4G_MODEM
    vehicle_load_saved_token();
#endif
    vehicle_control_start();
    usb_provision_start();
#endif
#if CONFIG_QCBY_ENABLE_4G_MODEM
    init_modem();
#endif

    const esp_partition_t *running = esp_ota_get_running_partition();
    const char *partition = running ? running->label : "unknown";
    esp_reset_reason_t reset = esp_reset_reason();
    const char *reason = reset_reason_label(reset);
    esp_err_t err = local_ota_confirm_running();
    if (err != ESP_OK && err != ESP_ERR_NOT_FOUND && err != ESP_FAIL) {
        ESP_LOGW(TAG, "Could not confirm running OTA image: %s", esp_err_to_name(err));
    }
    ESP_LOGI(TAG, STARTUP_FORMAT, partition, reason);
#if CONFIG_QCBY_VEHICLE_STATUS
    bool abnormal = reset == ESP_RST_BROWNOUT || reset == ESP_RST_PANIC ||
                    reset == ESP_RST_INT_WDT || reset == ESP_RST_TASK_WDT || reset == ESP_RST_WDT;
    event_log_add_critical("sys", abnormal ? 'W' : 'I', STARTUP_FORMAT, partition, reason);
    local_ota_set_ready();
#endif
#if CONFIG_QCBY_ENABLE_4G_MODEM
#if CONFIG_QCBY_VEHICLE_STATUS
    run_vehicle_status(&link);
#else
    bool success = wait_for_registration() && connect_ppp(&link) && sync_clock() && check_gateway();
    if (success) {
        // Retest beyond the short interval in which the modem previously closed PPP.
        vTaskDelay(pdMS_TO_TICKS(5000));
        success = check_gateway();
    }
    // Leave the modem powered down after the probe.
    ESP_ERROR_CHECK(gpio_set_level(MODEM_ENABLE, 0));
    ESP_LOGI(TAG, "PROBE_RESULT %s", success ? "PASS" : "FAIL");
#endif
#endif
}

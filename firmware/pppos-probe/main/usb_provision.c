#include "sdkconfig.h"

#if CONFIG_QCBY_VEHICLE_STATUS
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "byd_legacy_table.h"
#include "cJSON.h"
#include "driver/usb_serial_jtag.h"
#include "esp_ota_ops.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "local_wifi.h"
#include "mbedtls/base64.h"
#include "mbedtls/platform_util.h"
#include "usb_provision.h"
#include "vehicle_status.h"

#define RESPONSE_PREFIX "QCBY_RESP "
#define EVENT_PREFIX "QCBY_EVENT "
#define WIFI_SET_COMMAND "QCBY_WIFI_SET"
#define MAX_SCAN_RESULTS 15
#define MAX_SSID_BYTES 32
#define MAX_PASSWORD_BYTES 63
#define BASE64_LENGTH(bytes) (4 * (((bytes) + 2) / 3))
#define COMMAND_BUFFER_SIZE 160

_Static_assert(COMMAND_BUFFER_SIZE >= sizeof(WIFI_SET_COMMAND) + 2 +
               BASE64_LENGTH(MAX_SSID_BYTES) + BASE64_LENGTH(MAX_PASSWORD_BYTES),
               "The console must hold a complete Wi-Fi credential command");
_Static_assert(sizeof(((local_wifi_settings_t *)0)->ssid) > MAX_SSID_BYTES &&
               sizeof(((local_wifi_settings_t *)0)->password) > MAX_PASSWORD_BYTES,
               "Wi-Fi credential buffers must include terminators");

typedef enum {
    USB_LAN_READY,
    USB_WIFI_FAIL,
    USB_SCAN_DONE,
} usb_event_type_t;

typedef struct {
    usb_event_type_t type;
    union {
        struct {
            esp_ip4_addr_t ip;
            char ssid[33];
        } lan;
        const char *reason;
        struct {
            esp_err_t error;
            wifi_ap_record_t *records;
            uint16_t count;
        } scan;
    };
} usb_event_t;

static QueueHandle_t events;
static QueueHandle_t scan_results;
static bool scan_pending;

void usb_provision_init(void)
{
    events = xQueueCreate(8, sizeof(usb_event_t));
    scan_results = xQueueCreate(1, sizeof(usb_event_t));
    ESP_ERROR_CHECK(events && scan_results ? ESP_OK : ESP_ERR_NO_MEM);
}

void usb_provision_lan_ready(esp_ip4_addr_t ip, const char *ssid)
{
    usb_event_t event = { .type = USB_LAN_READY, .lan.ip = ip };
    strlcpy(event.lan.ssid, ssid, sizeof(event.lan.ssid));
    xQueueSend(events, &event, 0);
}

void usb_provision_wifi_fail(const char *reason)
{
    const usb_event_t event = { .type = USB_WIFI_FAIL, .reason = reason };
    xQueueSend(events, &event, 0);
}

void usb_provision_scan_done(esp_err_t error, wifi_ap_record_t *records, uint16_t count)
{
    const usb_event_t event = {
        .type = USB_SCAN_DONE,
        .scan = { .error = error, .records = records, .count = count },
    };
    if (xQueueSend(scan_results, &event, 0) != pdTRUE) free(records);
}

static void send_json(const char *prefix, cJSON *json, size_t capacity)
{
    // Write a complete record in one VFS call so ordinary console logs cannot split it.
    size_t prefix_len = strlen(prefix);
    char *line = malloc(capacity);
    if (line && json && cJSON_PrintPreallocated(json, line + prefix_len,
                                              capacity - prefix_len - 1, false)) {
        memcpy(line, prefix, prefix_len);
        size_t len = strlen(line);
        line[len] = '\n';
        (void)write(STDOUT_FILENO, line, len + 1);
    }
    free(line);
    cJSON_Delete(json);
}

static cJSON *new_response(const char *command)
{
    cJSON *json = cJSON_CreateObject();
    if (!cJSON_AddStringToObject(json, "cmd", command)) {
        cJSON_Delete(json);
        return NULL;
    }
    return json;
}

static void respond_error(const char *command, const char *error)
{
    cJSON *json = new_response(command);
    cJSON_AddBoolToObject(json, "ok", false);
    cJSON_AddStringToObject(json, "error", error);
    send_json(RESPONSE_PREFIX, json, 192);
}

static void add_ssid(cJSON *json, const char *key, const char *ssid)
{
    // SSIDs are octet strings. Preserve UTF-8 and replace malformed bytes for JSON output.
    char display[3 * MAX_SSID_BYTES + 1];
    char *out = display;
    const unsigned char *in = (const unsigned char *)ssid;
    size_t left = strnlen(ssid, MAX_SSID_BYTES);
    while (left) {
        unsigned char lead = *in;
        size_t length = lead < 0x80 ? 1 : lead < 0xe0 ? 2 : lead < 0xf0 ? 3 : 4;
        bool valid = length == 1;
        if (lead >= 0xc2 && lead <= 0xf4 && left >= length) {
            valid = (in[1] & 0xc0) == 0x80 &&
                    (lead != 0xe0 || in[1] >= 0xa0) && (lead != 0xed || in[1] < 0xa0) &&
                    (lead != 0xf0 || in[1] >= 0x90) && (lead != 0xf4 || in[1] < 0x90);
            for (size_t i = 2; valid && i < length; ++i) valid = (in[i] & 0xc0) == 0x80;
        }
        if (valid) {
            memcpy(out, in, length);
            out += length;
        } else {
            memcpy(out, "\xef\xbf\xbd", 3);
            out += 3;
            length = 1;
        }
        in += length;
        left -= length;
    }
    *out = '\0';
    cJSON_AddStringToObject(json, key, display);
}

static void add_lan_address(cJSON *json, esp_ip4_addr_t address)
{
    char ip[16] = "", url[sizeof("http://255.255.255.255/")] = "";
    if (address.addr) {
        snprintf(ip, sizeof(ip), IPSTR, IP2STR(&address));
        snprintf(url, sizeof(url), "http://%s/", ip);
    }
    cJSON_AddStringToObject(json, "ip", ip);
    cJSON_AddStringToObject(json, "url", url);
}

static void respond_network(bool hello)
{
    cJSON *json = new_response(hello ? "hello" : "net_info");
    if (hello) {
        const esp_partition_t *running = esp_ota_get_running_partition();
        byd_legacy_config_status_t legacy;
        byd_legacy_get_config(&legacy);
        cJSON_AddStringToObject(json, "chip", CONFIG_IDF_TARGET);
#if CONFIG_QCBY_ENABLE_4G_MODEM
        cJSON_AddBoolToObject(json, "has4g", true);
#else
        cJSON_AddBoolToObject(json, "has4g", false);
#endif
        cJSON_AddStringToObject(json, "partition", running ? running->label : "");
        cJSON_AddBoolToObject(json, "hasSeed", legacy.has_seed);
        cJSON_AddNumberToObject(json, "seedSize", 0);
        cJSON_AddStringToObject(json, "seedMode", "builtin");
    }
    local_wifi_status_t wifi;
    local_wifi_status(&wifi);
    cJSON_AddBoolToObject(json, "wifiOn", wifi.radio_on);
    cJSON_AddBoolToObject(json, "staConnected", wifi.station.ip.addr != 0);
    add_ssid(json, "staSsid", wifi.ssid);
    add_lan_address(json, wifi.station.ip);
    cJSON_AddStringToObject(json, "apSsid", local_wifi_ap_ssid());
    cJSON_AddStringToObject(json, "apPassword", local_wifi_ap_password());
    cJSON_AddStringToObject(json, "apIp", ADMIN_IP);
    cJSON_AddStringToObject(json, "lanCode", local_wifi_lan_code());
    // A 32-byte station SSID can occupy up to 192 bytes after JSON escaping.
    send_json(RESPONSE_PREFIX, json, 640);
}

static int strongest_first(const void *first, const void *second)
{
    const wifi_ap_record_t *a = first, *b = second;
    return (int)b->rssi - (int)a->rssi;
}

static void respond_scan(const usb_event_t *event)
{
    wifi_ap_record_t *records = event->scan.records;
    size_t count = event->scan.count;
    if (event->scan.error != ESP_OK) {
        respond_error("wifi_scan", esp_err_to_name(event->scan.error));
        free(records);
        return;
    }
    qsort(records, count, sizeof(*records), strongest_first);
    cJSON *json = new_response("wifi_scan");
    cJSON_AddBoolToObject(json, "ok", true);
    cJSON *aps = cJSON_AddArrayToObject(json, "aps");
    size_t accepted = 0;
    for (size_t i = 0; i < count && accepted < MAX_SCAN_RESULTS; ++i) {
        const char *ssid = (const char *)records[i].ssid;
        if (!ssid[0]) continue;
        bool duplicate = false;
        for (size_t j = 0; j < i && !duplicate; ++j) {
            duplicate = strncmp(ssid, (const char *)records[j].ssid, MAX_SSID_BYTES) == 0;
        }
        if (duplicate) continue;
        cJSON *ap = cJSON_CreateObject();
        if (!aps || !ap || !cJSON_AddItemToArray(aps, ap)) {
            cJSON_Delete(ap);
            break;
        }
        add_ssid(ap, "ssid", ssid);
        cJSON_AddNumberToObject(ap, "rssi", records[i].rssi);
        cJSON_AddBoolToObject(ap, "auth", records[i].authmode != WIFI_AUTH_OPEN);
        ++accepted;
    }
    free(records);
    send_json(RESPONSE_PREFIX, json, 4096);
}

static void send_event(const usb_event_t *event)
{
    cJSON *json = cJSON_CreateObject();
    if (event->type == USB_LAN_READY) {
        cJSON_AddStringToObject(json, "event", "lan_ready");
        add_lan_address(json, event->lan.ip);
        add_ssid(json, "ssid", event->lan.ssid);
        cJSON_AddStringToObject(json, "apSsid", local_wifi_ap_ssid());
        cJSON_AddStringToObject(json, "apPassword", local_wifi_ap_password());
        cJSON_AddStringToObject(json, "lanCode", local_wifi_lan_code());
    } else {
        cJSON_AddStringToObject(json, "event", "wifi_fail");
        cJSON_AddStringToObject(json, "reason", event->reason);
    }
    send_json(EVENT_PREFIX, json, 512);
}

static bool decode_credential(const char *base64, char *out, size_t max, size_t *length)
{
    if (!base64 || !base64[0] ||
            mbedtls_base64_decode((unsigned char *)out, max, length,
                                  (const unsigned char *)base64, strlen(base64)) != 0 ||
            memchr(out, '\0', *length)) return false;
    out[*length] = '\0';
    return true;
}

static void set_wifi(char *args)
{
    char *state;
    char *ssid = strtok_r(args, " \t", &state);
    char *password = strtok_r(NULL, " \t", &state);
    local_wifi_settings_t settings = {0};
    size_t ssid_len = 0, password_len = 0;
    bool valid = ssid && password && !strtok_r(NULL, " \t", &state) &&
        decode_credential(ssid, settings.ssid, MAX_SSID_BYTES, &ssid_len) && ssid_len > 0 &&
        (strcmp(password, "-") == 0 ||
         (decode_credential(password, settings.password, MAX_PASSWORD_BYTES, &password_len) &&
          (password_len == 0 || password_len >= 8)));
    esp_err_t error = valid ? local_wifi_apply_usb(&settings) : ESP_ERR_INVALID_ARG;
    mbedtls_platform_zeroize(&settings, sizeof(settings));
    if (error != ESP_OK) {
        respond_error("wifi_set", valid ? esp_err_to_name(error) : "invalid_credentials");
        return;
    }
    cJSON *json = new_response("wifi_set");
    cJSON_AddBoolToObject(json, "ok", true);
    cJSON_AddBoolToObject(json, "connecting", true);
    send_json(RESPONSE_PREFIX, json, 192);
}

static void handle_line(char *line, bool invalid)
{
    const size_t set_len = sizeof(WIFI_SET_COMMAND) - 1;
    bool wifi_set = strncmp(line, WIFI_SET_COMMAND, set_len) == 0 &&
                    (line[set_len] == ' ' || line[set_len] == '\t' || !line[set_len]);
    if (invalid) {
        if (wifi_set) respond_error("wifi_set", "invalid_credentials");
    } else if (wifi_set) {
        set_wifi(line + set_len);
    } else if (strcmp(line, "QCBY_HELLO") == 0) {
        respond_network(true);
    } else if (strcmp(line, "QCBY_NET_INFO") == 0) {
        respond_network(false);
    } else if (strcmp(line, "QCBY_WIFI_SCAN") == 0) {
        esp_err_t error = scan_pending ? ESP_ERR_INVALID_STATE : local_wifi_request_scan();
        if (error == ESP_OK) scan_pending = true;
        else respond_error("wifi_scan", esp_err_to_name(error));
#if CONFIG_QCBY_ENABLE_4G_MODEM
    } else {
        vehicle_console_handle_legacy(line);
#endif
    }
}

static void console_worker(void *arg)
{
    char line[COMMAND_BUFFER_SIZE] = {0};
    unsigned char bytes[64];
    size_t length = 0;
    bool invalid = false;
    for (;;) {
        local_wifi_expire_usb();
        usb_event_t event;
        while (xQueueReceive(events, &event, 0) == pdTRUE) send_event(&event);
        if (xQueueReceive(scan_results, &event, 0) == pdTRUE) {
            scan_pending = false;
            respond_scan(&event);
        }
        int count = usb_serial_jtag_read_bytes(bytes, sizeof(bytes), pdMS_TO_TICKS(50));
#if CONFIG_QCBY_ENABLE_4G_MODEM
        if (count == 0 && length == 1 && !invalid && vehicle_console_handle_shortcut(line[0])) {
            line[0] = '\0';
            length = 0;
        }
#endif
        for (int i = 0; i < count; ++i) {
            unsigned char byte = bytes[i];
            if (byte == '\r') continue;
            if (byte == '\n') {
                handle_line(line, invalid);
                mbedtls_platform_zeroize(line, sizeof(line));
                length = 0;
                invalid = false;
            } else if (!byte || length == sizeof(line) - 1) {
                invalid = true;
            } else if (!invalid) {
                line[length++] = (char)byte;
            }
        }
        mbedtls_platform_zeroize(bytes, sizeof(bytes));
    }
}

void usb_provision_start(void)
{
    ESP_ERROR_CHECK(xTaskCreate(console_worker, "usb_provision", 4096, NULL, 4, NULL) == pdPASS
                    ? ESP_OK : ESP_ERR_NO_MEM);
}
#endif

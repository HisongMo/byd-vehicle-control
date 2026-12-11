#include "sdkconfig.h"
#include "esp_ota_ops.h"
#include "local_ota.h"

esp_err_t local_ota_confirm_running(void)
{
    return esp_ota_mark_app_valid_cancel_rollback();
}

#if CONFIG_QCBY_VEHICLE_STATUS
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>

#include "ble_monitor.h"
#include "byd_legacy_table.h"
#include "esp_app_format.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "event_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "local_http.h"
#include "lwip/sockets.h"
#include "vehicle_operation.h"

#define OTA_MIN_BYTES 65536
#define OTA_BLOCK_BYTES 4096
#define OTA_UPLOAD_TIMEOUT_US INT64_C(120000000)

static atomic_bool ready;

bool local_ota_ready(void)
{
    return atomic_load(&ready);
}

bool local_ota_busy(void)
{
    return vehicle_operation_current() == VEHICLE_OP_OTA;
}

void local_ota_set_ready(void)
{
    atomic_store(&ready, true);
}

static esp_err_t legacy_success(httpd_req_t *req, const uint8_t *digest)
{
    cJSON *root = cJSON_CreateObject();
    if (!root) return httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, NULL);
    cJSON_AddBoolToObject(root, "ok", true);
    byd_legacy_config_status_t config;
    byd_legacy_get_config(&config);
    cJSON_AddBoolToObject(root, "hasSeed", config.has_seed);
    cJSON_AddNumberToObject(root, "seedSize", config.has_seed ? BYD_SEED_SIZE : 0);
    cJSON_AddBoolToObject(root, "ready", config.ready);
    cJSON_AddBoolToObject(root, "preconnect", config.preconnect);
    if (digest) {
        char hex[65];
        for (size_t i = 0; i < 32; ++i) snprintf(hex + i * 2, 3, "%02x", digest[i]);
        cJSON_AddStringToObject(root, "sha256", hex);
    }
    return local_http_json(req, root);
}

esp_err_t local_legacy_response(httpd_req_t *req, esp_err_t err, const uint8_t *digest)
{
    if (err == ESP_OK) return legacy_success(req, digest);
    const char *status = "500 Internal Server Error";
    const char *message = "老钥匙设置读写失败";
    if (err == ESP_ERR_INVALID_STATE) {
        status = "409 Conflict";
        message = "设备正在控车或维护，请稍后再试";
    } else if (err == ESP_ERR_INVALID_ARG || err == ESP_ERR_INVALID_SIZE) {
        status = "400 Bad Request";
        message = "请求参数错误，或种子表格式或长度不正确";
    } else if (err == ESP_ERR_TIMEOUT) {
        status = "408 Request Timeout";
        message = "操作超时，请核对当前状态";
    } else if (err == ESP_ERR_NOT_FOUND) {
        message = "设备没有可用的种子表分区";
    }
    return local_http_error(req, status, message, true);
}

const esp_partition_t *local_ota_target(const esp_partition_t *running)
{
    const esp_partition_t *target = esp_ota_get_next_update_partition(NULL);
    return running && target != running ? target : NULL;
}

static int legacy_seed_receive(void *ctx, uint8_t *out, size_t size)
{
    return httpd_req_recv(ctx, (char *)out, size);
}

static bool octet_stream(httpd_req_t *req)
{
    static const char media_type[] = "application/octet-stream";
    char type[sizeof(media_type) + 1];
    // Only the media type and its delimiter are needed, even if the parameters are long.
    esp_err_t type_err = httpd_req_get_hdr_value_str(req, "Content-Type", type, sizeof(type));
    return (type_err == ESP_OK || type_err == ESP_ERR_HTTPD_RESULT_TRUNC) &&
           strncasecmp(type, media_type, sizeof(media_type) - 1) == 0 &&
           (type[sizeof(media_type) - 1] == '\0' || type[sizeof(media_type) - 1] == ';');
}

esp_err_t local_ota_seed(httpd_req_t *req)
{
    if (local_http_authorize(req, false) == ACCESS_DENIED) return ESP_FAIL;
    if (req->content_len != BYD_SEED_SIZE) return local_legacy_response(req, ESP_ERR_INVALID_SIZE, NULL);
    if (!octet_stream(req)) {
        return local_http_error(req, "415 Unsupported Media Type", "请选择 bydseed.bin 二进制文件", true);
    }
    uint8_t digest[32];
    esp_err_t err = byd_legacy_upload(legacy_seed_receive, req, req->content_len, digest);
    if (err == ESP_OK) event_log_add_critical("ble", 'I', "老钥匙种子表已更新");
    else event_log_add_critical("ble", 'W', "老钥匙种子表上传失败 (%s)", esp_err_to_name(err));
    return local_legacy_response(req, err, digest);
}

static void ota_json(httpd_req_t *req, const char *status, const char *body)
{
    local_http_headers(req);
    httpd_resp_set_status(req, status);
    httpd_resp_set_type(req, "application/json; charset=utf-8");
    httpd_resp_sendstr(req, body);
}

static int ota_read(httpd_req_t *req, uint8_t *buffer, size_t size, int64_t deadline)
{
    if (esp_timer_get_time() >= deadline) return HTTPD_SOCK_ERR_TIMEOUT;
    return httpd_req_recv(req, (char *)buffer, size);
}

static bool ota_install(httpd_req_t *req, const esp_partition_t *target)
{
    uint8_t buffer[OTA_BLOCK_BYTES];
    esp_ota_handle_t handle = 0;
    bool preconnect_paused = false;
    const char *status = "500 Internal Server Error";
    const char *message;
    const int64_t deadline = esp_timer_get_time() + OTA_UPLOAD_TIMEOUT_US;
    size_t buffered = 0, written = 0;
    unsigned blocks = 0;
    int received;

    do {
        received = ota_read(req, buffer + buffered, sizeof(buffer) - buffered, deadline);
        if (received <= 0) goto receive_failed;
        buffered += received;
        if (buffer[0] != ESP_IMAGE_HEADER_MAGIC) {
            status = "400 Bad Request";
            message = "固件魔数无效，请选择 ESP32-C3 应用固件";
            goto failed;
        }
    } while (buffered < sizeof(esp_image_header_t));

    if (buffer[offsetof(esp_image_header_t, hash_appended)] != 1) {
        status = "400 Bad Request";
        message = "固件缺少 SHA-256 校验值";
        goto failed;
    }

    preconnect_paused = byd_legacy_pause_preconnect();
    if (!preconnect_paused) {
        status = "409 Conflict";
        message = "车机蓝牙暂未断开，请稍后再升级";
        goto failed;
    }
    if (esp_ota_begin(target, req->content_len, &handle) != ESP_OK) {
        message = "无法准备备用固件分区";
        goto failed;
    }
    for (;;) {
        if (esp_ota_write(handle, buffer, buffered) != ESP_OK) {
            message = "写入备用固件分区失败";
            goto failed;
        }
        written += buffered;
        if (++blocks == 8) {
            vTaskDelay(1);
            blocks = 0;
        }
        if (written == req->content_len) break;
        size_t remaining = req->content_len - written;
        received = ota_read(req, buffer, remaining < sizeof(buffer) ? remaining : sizeof(buffer), deadline);
        if (received <= 0) goto receive_failed;
        buffered = received;
    }

    esp_err_t err = esp_ota_end(handle);
    handle = 0; // esp_ota_end() consumes the handle even on verification failure.
    if (err != ESP_OK) {
        status = "400 Bad Request";
        message = "固件校验失败，请检查镜像完整性及型号";
        goto failed;
    }
    if (esp_ota_set_boot_partition(target) != ESP_OK) {
        message = "固件验证通过，但设置下次启动分区失败";
        goto failed;
    }
    return true;

receive_failed:
    status = received == HTTPD_SOCK_ERR_TIMEOUT ? "408 Request Timeout" : "400 Bad Request";
    message = received == HTTPD_SOCK_ERR_TIMEOUT ? "固件上传超时，请重新上传" : "固件上传中断或长度不足";
failed:
    if (handle) esp_ota_abort(handle);
    if (preconnect_paused) byd_legacy_end_settings();
    local_http_error(req, status, message, true);
    return false;
}

static void ota_worker(void *arg)
{
    httpd_req_t *req = arg;
    const esp_partition_t *target = req->user_ctx;
    bool installed = false;
    if (ble_monitor_set_ota_scan_paused(true)) {
        installed = ota_install(req, target);
    } else {
        local_http_error(req, "503 Service Unavailable", "蓝牙扫描暂未暂停，请稍后再升级", true);
    }
    if (installed) {
        char body[96];
        event_log_add_critical("sys", 'I', "网页 OTA 升级成功，切换至 %s 重启", target->label);
        snprintf(body, sizeof(body), "{\"ok\":true,\"target\":\"%s\",\"bytes\":%zu,\"rebooting\":true}",
                 target->label, req->content_len);
        httpd_resp_set_hdr(req, "Connection", "close");
        ota_json(req, "200 OK", body);
    } else {
        // Prevent unread upload data from being parsed as another HTTP request.
        shutdown(httpd_req_to_sockfd(req), SHUT_RD);
    }
    httpd_req_async_handler_complete(req);
    if (installed) {
        vTaskDelay(pdMS_TO_TICKS(1200));
        byd_legacy_end_settings();
        vehicle_operation_release(VEHICLE_OP_OTA);
        esp_restart();
    }
    ble_monitor_set_ota_scan_paused(false);
    vehicle_operation_release(VEHICLE_OP_OTA);
    vTaskDelete(NULL);
}

esp_err_t local_ota_upload(httpd_req_t *req)
{
    if (local_http_authorize(req, false) == ACCESS_DENIED) return ESP_FAIL;

    if (!local_ota_ready()) return local_http_error(req, "503 Service Unavailable", "设备正在启动，请稍后再升级", true);
    if (!octet_stream(req)) {
        return local_http_error(req, "415 Unsupported Media Type", "请上传二进制固件文件", true);
    }

    const esp_partition_t *target = local_ota_target(esp_ota_get_running_partition());
    if (!target) {
        return local_http_error(req, "503 Service Unavailable", "未找到备用固件分区", true);
    }
    if (req->content_len < OTA_MIN_BYTES || req->content_len > target->size) {
        return local_http_error(req, "400 Bad Request", "固件长度无效，必须至少为 64 KB 且不超过备用分区", true);
    }

    vehicle_operation_t owner = vehicle_operation_try_acquire(VEHICLE_OP_OTA);
    if (owner != VEHICLE_OP_IDLE) {
        const char *message = owner == VEHICLE_OP_CONTROL ? "控车进行中，请稍后再升级" :
                              owner == VEHICLE_OP_OTA ? "已有固件升级正在进行" :
                              "设备正在维护，请稍后再升级";
        return local_http_error(req, "409 Conflict", message, true);
    }
    httpd_req_t *async_req;
    if (httpd_req_async_handler_begin(req, &async_req) == ESP_OK) {
        async_req->user_ctx = (void *)target;
        if (xTaskCreate(ota_worker, "web_ota", 8192, async_req, 4, NULL) == pdPASS) return ESP_OK;
        httpd_req_async_handler_complete(async_req);
    }
    vehicle_operation_release(VEHICLE_OP_OTA);
    return local_http_error(req, "503 Service Unavailable", "设备内存暂时不足，请稍后再升级", true);
}

#endif

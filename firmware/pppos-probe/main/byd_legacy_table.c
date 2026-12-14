#include "sdkconfig.h"

#if CONFIG_QCBY_VEHICLE_STATUS
#include "byd_legacy_table.h"

#include <stdio.h>
#include <string.h>

#include "esp_log.h"
#include "esp_partition.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "mbedtls/platform_util.h"
#include "mbedtls/sha256.h"
#include "nvs.h"
#include "vehicle_operation.h"

#define SECTOR_SIZE 0x1000
#define SEED_ERASE_SIZE 0x41000
#define UPLOAD_LIMIT_US INT64_C(45000000)

typedef struct {
    uint8_t mode;
    uint8_t car_addr_type;
    uint8_t car_mac[6];
    uint8_t uid11[11];
    uint8_t pwd14[14];
    uint8_t has_pwd;
} stored_config_t;

typedef struct {
    uint8_t version, car_addr_type;
    uint8_t car_mac[6];
    byd_legacy_gatt_t handles;
} stored_gatt_t;

#define GATT_CACHE_VERSION 1
#define GATT_CACHE_KEY "gatt_cache"
#define PRECONNECT_KEY "preconn_v1"

static const char *const mode_names[] = {"ble_first", "ble_only", "cloud_only"};
static const uint8_t seed_magic[] = "BYDSEED1";
#define MAGIC_LEN (sizeof(seed_magic) - 1)

static SemaphoreHandle_t mutex;
static const esp_partition_t *partition;
static bool has_seed, in_use, updating, selftest_ok, gatt_suspect;
static bool preconnect = true;
static stored_config_t config;
static stored_gatt_t gatt_cache;

static bool has_car(const stored_config_t *cfg)
{
    static const uint8_t empty[6];
    return memcmp(cfg->car_mac, empty, sizeof(empty)) != 0;
}

static bool has_uid(const stored_config_t *cfg)
{
    for (size_t i = 0; i < sizeof(cfg->uid11); ++i) {
        if (cfg->uid11[i] < '0' || cfg->uid11[i] > '9') return false;
    }
    return true;
}

static bool valid_handles(const byd_legacy_gatt_t *handles)
{
    return handles->tx_handle && handles->rx_handle &&
           handles->tx_handle != handles->rx_handle &&
           handles->cccd_handle > handles->rx_handle &&
           handles->cccd_handle != handles->tx_handle;
}

static bool cache_matches_config(void)
{
    return gatt_cache.version == GATT_CACHE_VERSION && has_car(&config) &&
           gatt_cache.car_addr_type == config.car_addr_type &&
           memcmp(gatt_cache.car_mac, config.car_mac, sizeof(config.car_mac)) == 0 &&
           valid_handles(&gatt_cache.handles);
}

static esp_err_t clear_gatt_locked(void)
{
    memset(&gatt_cache, 0, sizeof(gatt_cache));
    gatt_suspect = false;
    nvs_handle_t nvs;
    esp_err_t err = nvs_open("qcby_byd", NVS_READWRITE, &nvs);
    if (err != ESP_OK) return err;
    err = nvs_erase_key(nvs, GATT_CACHE_KEY);
    if (err == ESP_OK) err = nvs_commit(nvs);
    nvs_close(nvs);
    return err == ESP_ERR_NVS_NOT_FOUND ? ESP_OK : err;
}

static bool seed_valid(void)
{
    uint8_t readback[MAGIC_LEN];
    return partition && esp_partition_read(partition, 0, readback, sizeof(readback)) == ESP_OK &&
           memcmp(readback, seed_magic, sizeof(readback)) == 0;
}

void byd_legacy_store_init(void)
{
    mutex = xSemaphoreCreateMutex();
    configASSERT(mutex);
    selftest_ok = byd_legacy_selftest();
    if (selftest_ok) ESP_LOGI("byd_legacy", "BYD_LEGACY_SELFTEST_OK");
    else ESP_LOGE("byd_legacy", "BYD_LEGACY_SELFTEST_FAILED");
    nvs_handle_t nvs;
    preconnect = true;
    gatt_suspect = false;
#if CONFIG_QCBY_ENABLE_4G_MODEM
    const stored_config_t defaults = { .mode = BYD_BLE_FIRST };
#else
    const stored_config_t defaults = { .mode = BYD_BLE_ONLY };
#endif
    config = defaults;
    if (nvs_open("qcby_byd", NVS_READONLY, &nvs) == ESP_OK) {
        size_t size = sizeof(config);
        if (nvs_get_blob(nvs, "config_v1", &config, &size) != ESP_OK || size != sizeof(config) ||
                config.mode > BYD_CLOUD_ONLY || config.car_addr_type > 1 || config.has_pwd > 1) {
            config = defaults;
        }
        size = sizeof(gatt_cache);
        if (nvs_get_blob(nvs, GATT_CACHE_KEY, &gatt_cache, &size) != ESP_OK ||
                size != sizeof(gatt_cache) || !cache_matches_config()) {
            memset(&gatt_cache, 0, sizeof(gatt_cache));
        }
        uint8_t enabled;
        if (nvs_get_u8(nvs, PRECONNECT_KEY, &enabled) == ESP_OK && enabled <= 1) preconnect = enabled != 0;
        nvs_close(nvs);
    }
    partition = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_ANY, "bydtab");
    if (!partition) {
        partition = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_ANY, "smsdata");
    }
    if (partition && (partition->size < SEED_ERASE_SIZE || partition->encrypted)) partition = NULL;
    has_seed = seed_valid();
}

const char *byd_legacy_mode_name(byd_legacy_mode_t mode)
{
    return mode_names[mode];
}

void byd_legacy_get_config(byd_legacy_config_status_t *out)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    *out = (byd_legacy_config_status_t){
        .mode = config.mode, .has_seed = has_seed, .has_uid = has_uid(&config),
        .has_pwd = config.has_pwd, .car_addr_type = config.car_addr_type, .preconnect = preconnect,
    };
    const uint8_t *mac = config.car_mac;
    if (has_car(&config)) {
        snprintf(out->car_mac, sizeof(out->car_mac), "%02X:%02X:%02X:%02X:%02X:%02X",
                 mac[5], mac[4], mac[3], mac[2], mac[1], mac[0]);
    }
    out->ready = selftest_ok && has_seed && out->car_mac[0] && out->has_uid && out->has_pwd;
    xSemaphoreGive(mutex);
}

static esp_err_t save_config(const stored_config_t *next)
{
    // One NVS entry keeps a multi-field update together across a reset.
    if (memcmp(&config, next, sizeof(config)) == 0) return ESP_OK;
    nvs_handle_t nvs;
    esp_err_t err = nvs_open("qcby_byd", NVS_READWRITE, &nvs);
    if (err != ESP_OK) return err;
    err = nvs_set_blob(nvs, "config_v1", next, sizeof(*next));
    if (err == ESP_OK) err = nvs_commit(nvs);
    nvs_close(nvs);
    if (err == ESP_OK) config = *next;
    return err;
}

static esp_err_t save_preconnect(bool enabled)
{
    if (enabled == preconnect) return ESP_OK;
    nvs_handle_t nvs;
    esp_err_t err = nvs_open("qcby_byd", NVS_READWRITE, &nvs);
    if (err != ESP_OK) return err;
    err = nvs_set_u8(nvs, PRECONNECT_KEY, enabled);
    if (err == ESP_OK) err = nvs_commit(nvs);
    nvs_close(nvs);
    if (err == ESP_OK) preconnect = enabled;
    return err;
}

static int hex_digit(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static bool parse_hex(const char *value, uint8_t *dst, size_t count, bool mac)
{
    if (strlen(value) != count * 2 + (mac ? count - 1 : 0)) return false;
    for (size_t i = 0; i < count; ++i) {
        int high = hex_digit(*value++), low = hex_digit(*value++);
        if (high < 0 || low < 0) return false;
        dst[mac ? count - 1 - i : i] = (uint8_t)((high << 4) | low);
        if (mac && i + 1 < count && *value++ != ':') return false;
    }
    return true;
}

static bool apply_field(stored_config_t *next, const char *key, const char *value)
{
    if (strcmp(key, "mode") == 0) {
        for (uint8_t i = 0; i <= BYD_CLOUD_ONLY; ++i) {
            if (strcmp(value, mode_names[i]) == 0) {
                next->mode = i;
                return true;
            }
        }
        return false;
    }
    if (strcmp(key, "car_mac") == 0) {
        return parse_hex(value, next->car_mac, sizeof(next->car_mac), true) && has_car(next);
    }
    if (strcmp(key, "car_addr_type") == 0) {
        if (strcmp(value, "0") != 0 && strcmp(value, "1") != 0) return false;
        next->car_addr_type = value[0] - '0';
        return true;
    }
    if (strcmp(key, "uid11") == 0) {
        if (!*value) return true;
        if (strlen(value) != sizeof(next->uid11)) return false;
        memcpy(next->uid11, value, sizeof(next->uid11));
        return has_uid(next);
    }
    if (strcmp(key, "pwd14") == 0) {
        if (!*value) return true;
        if (!parse_hex(value, next->pwd14, sizeof(next->pwd14), false)) return false;
        next->has_pwd = 1;
        return true;
    }
    return false;
}

esp_err_t byd_legacy_update_config(char *body)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    if (in_use || updating) {
        xSemaphoreGive(mutex);
        return ESP_ERR_INVALID_STATE;
    }
    stored_config_t next = config;
    bool enabled = preconnect;
    esp_err_t err = ESP_OK;
    char *save = NULL;
    for (char *line = strtok_r(body, "\r\n", &save); line; line = strtok_r(NULL, "\r\n", &save)) {
        char *value = strchr(line, '=');
        if (!value) {
            err = ESP_ERR_INVALID_ARG;
            break;
        }
        *value++ = '\0';
        if (strcmp(line, "preconnect") == 0 && (strcmp(value, "0") == 0 || strcmp(value, "1") == 0)) {
            enabled = value[0] == '1';
        } else if (!apply_field(&next, line, value)) {
            err = ESP_ERR_INVALID_ARG;
            break;
        }
    }
    bool car_changed = next.car_addr_type != config.car_addr_type ||
                       memcmp(next.car_mac, config.car_mac, sizeof(config.car_mac)) != 0;
    bool invalidate = car_changed || (next.mode == BYD_CLOUD_ONLY && config.mode != BYD_CLOUD_ONLY) ||
                      memcmp(next.uid11, config.uid11, sizeof(config.uid11)) != 0 ||
                      memcmp(next.pwd14, config.pwd14, sizeof(config.pwd14)) != 0 || next.has_pwd != config.has_pwd;
    if (err == ESP_OK && car_changed) {
        // Erase first so a power loss or a later switch back cannot revive the old handles.
        err = clear_gatt_locked();
    }
    if (err == ESP_OK) {
        err = save_config(&next);
        if (err == ESP_OK && invalidate) byd_legacy_disconnect();
    }
    if (err == ESP_OK) {
        bool was_enabled = preconnect;
        err = save_preconnect(enabled);
        if (err == ESP_OK && was_enabled && !enabled) byd_legacy_disconnect();
    }
    mbedtls_platform_zeroize(&next, sizeof(next));
    xSemaphoreGive(mutex);
    return err;
}

esp_err_t byd_legacy_clear(bool seed, bool credentials)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = ESP_OK;
    if (in_use || updating) {
        err = ESP_ERR_INVALID_STATE;
    } else {
        if (seed || credentials) byd_legacy_disconnect();
        if (seed || credentials) err = clear_gatt_locked();
        if (err != ESP_OK) {
            xSemaphoreGive(mutex);
            return err;
        }
        if (seed) {
            has_seed = false;
            err = partition ? esp_partition_erase_range(partition, 0, SECTOR_SIZE) : ESP_ERR_NOT_FOUND;
        }
        if (credentials) {
            stored_config_t next = config;
            memset(next.uid11, 0, sizeof(next.uid11));
            memset(next.pwd14, 0, sizeof(next.pwd14));
            next.has_pwd = 0;
            esp_err_t saved = save_config(&next);
            if (err == ESP_OK) err = saved;
        }
    }
    xSemaphoreGive(mutex);
    return err;
}

static esp_err_t read_seed_bytes(int (*receive)(void *, uint8_t *, size_t), void *ctx,
                                 uint8_t *out, size_t size, int64_t deadline)
{
    while (size) {
        if (esp_timer_get_time() >= deadline) return ESP_ERR_TIMEOUT;
        int bytes = receive(ctx, out, size);
        if (bytes <= 0 || (size_t)bytes > size) return ESP_ERR_INVALID_SIZE;
        out += bytes;
        size -= bytes;
    }
    return ESP_OK;
}

static esp_err_t write_seed(int (*receive)(void *, uint8_t *, size_t), void *ctx,
                            const uint8_t head[BYD_SEED_HEADER], int64_t deadline, uint8_t sha256[32])
{
    uint8_t chunk[1024];
    mbedtls_sha256_context sha;
    mbedtls_sha256_init(&sha);
    esp_err_t err = esp_partition_erase_range(partition, 0, SECTOR_SIZE);
    if (err == ESP_OK) err = esp_partition_erase_range(partition, SECTOR_SIZE, SEED_ERASE_SIZE - SECTOR_SIZE);
    if (err == ESP_OK && (mbedtls_sha256_starts(&sha, 0) != 0 ||
                         mbedtls_sha256_update(&sha, head, BYD_SEED_HEADER) != 0)) err = ESP_FAIL;
    for (size_t offset = BYD_SEED_HEADER; err == ESP_OK && offset < BYD_SEED_SIZE; offset += sizeof(chunk)) {
        err = read_seed_bytes(receive, ctx, chunk, sizeof(chunk), deadline);
        if (err == ESP_OK && mbedtls_sha256_update(&sha, chunk, sizeof(chunk)) != 0) err = ESP_FAIL;
        if (err == ESP_OK) err = esp_partition_write(partition, offset, chunk, sizeof(chunk));
    }
    if (err == ESP_OK && mbedtls_sha256_finish(&sha, sha256) != 0) err = ESP_FAIL;
    if (err == ESP_OK) {
        // Program the validity marker last, after the full payload and the rest of the header.
        err = esp_partition_write(partition, MAGIC_LEN, head + MAGIC_LEN, BYD_SEED_HEADER - MAGIC_LEN);
        if (err == ESP_OK) err = esp_partition_write(partition, 0, head, MAGIC_LEN);
        if (err == ESP_OK && (esp_partition_read(partition, 0, chunk, BYD_SEED_HEADER) != ESP_OK ||
                memcmp(chunk, head, BYD_SEED_HEADER) != 0)) err = ESP_FAIL;
        if (err != ESP_OK) {
            esp_err_t erase = esp_partition_erase_range(partition, 0, SECTOR_SIZE);
            if (erase != ESP_OK) err = erase;
        }
    }
    mbedtls_sha256_free(&sha);
    mbedtls_platform_zeroize(chunk, sizeof(chunk));
    return err;
}

esp_err_t byd_legacy_upload(int (*receive)(void *, uint8_t *, size_t), void *ctx, size_t length,
                           uint8_t sha256[32])
{
    if (length != BYD_SEED_SIZE) return ESP_ERR_INVALID_SIZE;
    if (!partition) return ESP_ERR_NOT_FOUND;
    if (vehicle_operation_try_acquire(VEHICLE_OP_LEGACY) != VEHICLE_OP_IDLE) return ESP_ERR_INVALID_STATE;

    const int64_t deadline = esp_timer_get_time() + UPLOAD_LIMIT_US;
    uint8_t head[BYD_SEED_HEADER];
    esp_err_t err = read_seed_bytes(receive, ctx, head, sizeof(head), deadline);
    if (err == ESP_OK && memcmp(head, seed_magic, MAGIC_LEN) != 0) err = ESP_ERR_INVALID_ARG;
    if (err == ESP_OK) {
        if (byd_legacy_pause_preconnect()) {
            xSemaphoreTake(mutex, portMAX_DELAY);
            updating = true;
            has_seed = false;
            xSemaphoreGive(mutex);
            err = write_seed(receive, ctx, head, deadline, sha256);
            xSemaphoreTake(mutex, portMAX_DELAY);
            has_seed = err == ESP_OK;
            updating = false;
            xSemaphoreGive(mutex);
            byd_legacy_end_settings();
        } else {
            err = ESP_ERR_INVALID_STATE;
        }
    }
    mbedtls_platform_zeroize(head, sizeof(head));
    vehicle_operation_release(VEHICLE_OP_LEGACY);
    return err;
}

static uint32_t read_le32(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

esp_err_t byd_legacy_open_key(byd_legacy_key_t *key, bool manual_probe)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = ESP_ERR_INVALID_STATE;
    if (!in_use && !updating && selftest_ok && has_seed && has_car(&config) && has_uid(&config) &&
            config.has_pwd && (manual_probe || config.mode != BYD_CLOUD_ONLY)) {
        uint8_t head[BYD_SEED_HEADER];
        err = esp_partition_read(partition, 0, head, sizeof(head));
        if (err == ESP_OK && memcmp(head, seed_magic, MAGIC_LEN) != 0) {
            has_seed = false;
            err = ESP_ERR_INVALID_STATE;
        }
        if (err == ESP_OK) {
            key->car_addr_type = config.car_addr_type;
            memcpy(key->car_mac, config.car_mac, sizeof(key->car_mac));
            memcpy(key->uid11, config.uid11, sizeof(key->uid11));
            memcpy(key->pwd14, config.pwd14, sizeof(key->pwd14));
            memcpy(key->ka, head + 8, sizeof(key->ka));
            key->words.w1 = read_le32(head + 0x1c);
            key->words.w2 = read_le32(head + 0x20);
            key->words.c3 = read_le32(head + 0x24);
            for (size_t i = 0; i < 16; ++i) key->words.basis[i] = read_le32(head + 0x28 + i * 4);
            in_use = true;
        }
        mbedtls_platform_zeroize(head, sizeof(head));
    }
    xSemaphoreGive(mutex);
    return err;
}

void byd_legacy_close_key(void)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    in_use = false;
    xSemaphoreGive(mutex);
}

bool byd_legacy_get_gatt(byd_legacy_gatt_t *out)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    bool hit = in_use && !gatt_suspect && cache_matches_config();
    if (hit) *out = gatt_cache.handles;
    xSemaphoreGive(mutex);
    return hit;
}

esp_err_t byd_legacy_save_gatt(const byd_legacy_gatt_t *handles)
{
    if (!valid_handles(handles)) return ESP_ERR_INVALID_ARG;
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = ESP_ERR_INVALID_STATE;
    if (in_use) {
        stored_gatt_t next = {
            .version = GATT_CACHE_VERSION, .car_addr_type = config.car_addr_type, .handles = *handles,
        };
        memcpy(next.car_mac, config.car_mac, sizeof(next.car_mac));
        err = ESP_OK;
        if (!cache_matches_config() || gatt_cache.handles.tx_handle != handles->tx_handle ||
                gatt_cache.handles.rx_handle != handles->rx_handle ||
                gatt_cache.handles.cccd_handle != handles->cccd_handle) {
            nvs_handle_t nvs;
            err = nvs_open("qcby_byd", NVS_READWRITE, &nvs);
            if (err == ESP_OK) {
                err = nvs_set_blob(nvs, GATT_CACHE_KEY, &next, sizeof(next));
                if (err == ESP_OK) err = nvs_commit(nvs);
                nvs_close(nvs);
            }
        }
        if (err == ESP_OK) {
            gatt_cache = next;
            gatt_suspect = false;
        }
    }
    xSemaphoreGive(mutex);
    return err;
}

void byd_legacy_mark_gatt_suspect(void)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    gatt_suspect = true;
    xSemaphoreGive(mutex);
}

bool byd_legacy_read_seed(const byd_legacy_key_t *key, uint16_t g2, uint8_t seed[16])
{
    uint8_t w0[4];
    if (esp_partition_read(partition, BYD_SEED_HEADER + (size_t)g2 * sizeof(w0), w0, sizeof(w0)) != ESP_OK) {
        return false;
    }
    byd_legacy_derive_seed(w0, &key->words, g2, seed);
    return true;
}
#endif

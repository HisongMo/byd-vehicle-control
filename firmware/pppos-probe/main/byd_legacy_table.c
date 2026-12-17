#include "sdkconfig.h"

#if CONFIG_QCBY_VEHICLE_STATUS
#include "byd_legacy_table.h"

#include <stdio.h>
#include <string.h>

#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "mbedtls/platform_util.h"
#include "nvs.h"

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
#define UNLOCK_CMD_KEY "unlock_cmd_v1"

static const char *const mode_names[] = {"ble_first", "ble_only", "cloud_only"};

static SemaphoreHandle_t mutex;
static bool in_use, selftest_ok, gatt_suspect;
static bool preconnect = true;
static uint8_t unlock_cmd = BYD_CMD_UNLOCK;
static stored_config_t config;
static uint32_t legacy_config_revision;
static stored_gatt_t gatt_cache;

static bool has_car(const stored_config_t *cfg)
{
    static const uint8_t empty[6] = {0};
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

esp_err_t byd_legacy_clear_gatt(void)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = in_use ? ESP_ERR_INVALID_STATE : clear_gatt_locked();
    xSemaphoreGive(mutex);
    return err;
}

void byd_legacy_store_init(void)
{
    mutex = xSemaphoreCreateMutex();
    configASSERT(mutex);
    selftest_ok = byd_legacy_selftest();
    if (selftest_ok) ESP_LOGI("byd_legacy", "BYD_LEGACY_SELFTEST_OK (seedless)");
    else ESP_LOGE("byd_legacy", "BYD_LEGACY_SELFTEST_FAILED");
    nvs_handle_t nvs;
    preconnect = true;
    unlock_cmd = BYD_CMD_UNLOCK;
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
        uint8_t cmd;
        if (nvs_get_u8(nvs, UNLOCK_CMD_KEY, &cmd) == ESP_OK && byd_unlock_command(cmd)) unlock_cmd = cmd;
        nvs_close(nvs);
    }
}

const char *byd_legacy_mode_name(byd_legacy_mode_t mode)
{
    return mode_names[mode];
}

void byd_legacy_get_config(byd_legacy_config_status_t *out)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    *out = (byd_legacy_config_status_t){
        .mode = config.mode, .has_seed = selftest_ok, .has_uid = has_uid(&config),
        .has_pwd = config.has_pwd, .car_addr_type = config.car_addr_type, .preconnect = preconnect,
        .config_revision = legacy_config_revision,
    };
    const uint8_t *mac = config.car_mac;
    if (has_car(&config)) {
        snprintf(out->car_mac, sizeof(out->car_mac), "%02X:%02X:%02X:%02X:%02X:%02X",
                 mac[5], mac[4], mac[3], mac[2], mac[1], mac[0]);
    }
    out->ready = selftest_ok && out->car_mac[0] && out->has_uid && out->has_pwd;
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
    if (err == ESP_OK) {
        config = *next;
        ++legacy_config_revision;
    }
    return err;
}

esp_err_t byd_legacy_set_car_addr_type(uint8_t addr_type)
{
    if (addr_type > 1) return ESP_ERR_INVALID_ARG;
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = in_use ? ESP_ERR_INVALID_STATE : ESP_OK;
    if (err == ESP_OK && config.car_addr_type != addr_type) {
        stored_config_t next = config;
        next.car_addr_type = addr_type;
        err = clear_gatt_locked();
        if (err == ESP_OK) err = save_config(&next);
        mbedtls_platform_zeroize(&next, sizeof(next));
    }
    xSemaphoreGive(mutex);
    // Applying a profile must release the idle link even for an opcode-only change.
    if (err == ESP_OK) byd_legacy_disconnect();
    return err;
}

static esp_err_t save_u8(const char *key, uint8_t value)
{
    nvs_handle_t nvs;
    esp_err_t err = nvs_open("qcby_byd", NVS_READWRITE, &nvs);
    if (err != ESP_OK) return err;
    err = nvs_set_u8(nvs, key, value);
    if (err == ESP_OK) err = nvs_commit(nvs);
    nvs_close(nvs);
    return err;
}

static esp_err_t save_preconnect(bool enabled)
{
    if (enabled == preconnect) return ESP_OK;
    esp_err_t err = save_u8(PRECONNECT_KEY, enabled);
    if (err == ESP_OK) preconnect = enabled;
    return err;
}

uint8_t byd_legacy_unlock_cmd(void)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    uint8_t cmd = unlock_cmd;
    xSemaphoreGive(mutex);
    return cmd;
}

static esp_err_t save_unlock_cmd_locked(uint8_t cmd)
{
    if (!byd_unlock_command(cmd)) return ESP_ERR_INVALID_ARG;
    if (cmd == unlock_cmd) return ESP_OK;
    esp_err_t err = save_u8(UNLOCK_CMD_KEY, cmd);
    if (err == ESP_OK) {
        unlock_cmd = cmd;
    } else if (save_u8(UNLOCK_CMD_KEY, unlock_cmd) != ESP_OK) {
        // A failed NVS update may already have written the new entry.
        ESP_LOGE("byd_legacy", "Could not restore previous unlock command");
    }
    return err;
}

esp_err_t byd_legacy_set_unlock_cmd(uint8_t cmd)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = save_unlock_cmd_locked(cmd);
    xSemaphoreGive(mutex);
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
    if (in_use) {
        xSemaphoreGive(mutex);
        return ESP_ERR_INVALID_STATE;
    }
    stored_config_t next = config;
    bool enabled = preconnect;
    uint8_t cmd = unlock_cmd;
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
        } else if (strcmp(line, "unlock_cmd") == 0) {
            if (!strcmp(value, "05")) cmd = BYD_CMD_UNLOCK;
            else if (!strcmp(value, "06")) cmd = BYD_CMD_UNLOCK_ALT;
            else {
                err = ESP_ERR_INVALID_ARG;
                break;
            }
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
    if (err == ESP_OK) err = save_unlock_cmd_locked(cmd);
    mbedtls_platform_zeroize(&next, sizeof(next));
    xSemaphoreGive(mutex);
    return err;
}

esp_err_t byd_legacy_clear(bool seed, bool credentials)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = ESP_OK;
    if (in_use) {
        err = ESP_ERR_INVALID_STATE;
    } else {
        if (seed || credentials) byd_legacy_disconnect();
        if (seed || credentials) err = clear_gatt_locked();
        if (err != ESP_OK) {
            xSemaphoreGive(mutex);
            return err;
        }
        if (credentials) {
            stored_config_t next = config;
            memset(next.uid11, 0, sizeof(next.uid11));
            memset(next.pwd14, 0, sizeof(next.pwd14));
            next.has_pwd = 0;
            err = save_config(&next);
        }
    }
    xSemaphoreGive(mutex);
    return err;
}

esp_err_t byd_legacy_open_key(byd_legacy_key_t *key, bool manual_probe)
{
    xSemaphoreTake(mutex, portMAX_DELAY);
    esp_err_t err = ESP_ERR_INVALID_STATE;
    if (!in_use && selftest_ok && has_car(&config) && has_uid(&config) &&
            config.has_pwd && (manual_probe || config.mode != BYD_CLOUD_ONLY)) {
        key->car_addr_type = config.car_addr_type;
        memcpy(key->car_mac, config.car_mac, sizeof(key->car_mac));
        memcpy(key->uid11, config.uid11, sizeof(key->uid11));
        memcpy(key->pwd14, config.pwd14, sizeof(key->pwd14));
        memcpy(key->ka, byd_legacy_ka, sizeof(key->ka));
        in_use = true;
        err = ESP_OK;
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
    (void)key;
    byd_legacy_derive_seed(g2, seed);
    return true;
}
#endif

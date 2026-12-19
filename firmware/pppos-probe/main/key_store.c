#include "sdkconfig.h"

#if CONFIG_QCBY_VEHICLE_STATUS
#include "key_store.h"
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include "esp_log.h"
#include "mbedtls/md.h"
#include "mbedtls/platform_util.h"
#include "nvs.h"

#define UNDO_KEY "key_undo_v1"
#define UNSET_BYTE 255
#define KEY_BYTES 112
static atomic_bool storage_ready;
static const char *const record_names[] = { NULL, "config_v1", "dk_v1" };

typedef struct {
    uint8_t version, kind, len, selection, preconnect;
    uint8_t bytes[KEY_BYTES];
} key_image_t;

bool key_store_ready(void)
{
    return atomic_load(&storage_ready);
}

static esp_err_t read_optional_byte(nvs_handle_t nvs, const char *name, uint8_t *v, uint8_t limit)
{
    esp_err_t err = nvs_get_u8(nvs, name, v);
    if (err == ESP_ERR_NVS_NOT_FOUND) {
        *v = UNSET_BYTE;
        return ESP_OK;
    }
    if (err != ESP_OK) return err;
    return *v <= limit ? ESP_OK : ESP_FAIL;
}

static esp_err_t read_image(nvs_handle_t nvs, key_record_t kind, key_image_t *out)
{
    *out = (key_image_t){ .version = 1, .kind = kind };
    esp_err_t err = read_optional_byte(nvs, "key_mode_v1", &out->selection, 2);
    if (err == ESP_OK) err = read_optional_byte(nvs, "preconn_v1", &out->preconnect, 1);
    if (err == ESP_OK && kind != KEY_SELECT_ONLY) {
        size_t size = sizeof(out->bytes);
        err = nvs_get_blob(nvs, record_names[kind], out->bytes, &size);
        if (err == ESP_ERR_NVS_NOT_FOUND) return ESP_OK;
        if (err == ESP_OK) {
            if (!size || size > sizeof(out->bytes)) return ESP_FAIL;
            out->len = size;
        }
    }
    return err;
}

static esp_err_t erase_optional(nvs_handle_t nvs, const char *key)
{
    esp_err_t err = nvs_erase_key(nvs, key);
    return err == ESP_ERR_NVS_NOT_FOUND ? ESP_OK : err;
}

static esp_err_t write_optional_byte(nvs_handle_t nvs, const char *key, uint8_t value)
{
    return value == UNSET_BYTE ? erase_optional(nvs, key) : nvs_set_u8(nvs, key, value);
}

// Re-read all fields, including those which were already equal. On recovery
// avoid rewriting a field that never changed (e.g. after a full NVS error).
static esp_err_t apply_image(nvs_handle_t nvs, const key_image_t *desired)
{
    key_image_t actual;
    esp_err_t err = read_image(nvs, desired->kind, &actual);
    if (err == ESP_OK && desired->kind != KEY_SELECT_ONLY &&
            (actual.len != desired->len || memcmp(actual.bytes, desired->bytes, desired->len))) {
        const char *key = record_names[desired->kind];
        err = desired->len ? nvs_set_blob(nvs, key, desired->bytes, desired->len) : erase_optional(nvs, key);
    }
    if (err == ESP_OK && actual.preconnect != desired->preconnect)
        err = write_optional_byte(nvs, "preconn_v1", desired->preconnect);
    if (err == ESP_OK && actual.selection != desired->selection)
        err = write_optional_byte(nvs, "key_mode_v1", desired->selection);
    if (err == ESP_OK) err = nvs_commit(nvs);
    if (err == ESP_OK) err = read_image(nvs, desired->kind, &actual);
    if (err == ESP_OK && memcmp(&actual, desired, sizeof(actual))) err = ESP_FAIL;
    mbedtls_platform_zeroize(&actual, sizeof(actual));
    return err;
}

static esp_err_t finish_image(nvs_handle_t nvs)
{
    esp_err_t err = erase_optional(nvs, UNDO_KEY);
    if (err == ESP_OK) err = nvs_commit(nvs);
    return err;
}

static void storage_fault(void)
{
    atomic_store(&storage_ready, false);
    ESP_LOGE("key_store", "Key storage recovery required; key operations disabled until restart");
}

void key_store_init(void)
{
    // Recover before either BLE module loads credentials. Keep the original
    // v1 records for OTA compatibility and never migrate on an ordinary boot.
    nvs_handle_t nvs;
    atomic_store(&storage_ready, false);
    esp_err_t err = nvs_open("qcby_byd", NVS_READONLY, &nvs);
    if (err == ESP_ERR_NVS_NOT_FOUND) {
        atomic_store(&storage_ready, true);
        return;
    }
    if (err != ESP_OK) { storage_fault(); return; }
    key_image_t old = {0};
    size_t size = sizeof(old);
    err = nvs_get_blob(nvs, UNDO_KEY, &old, &size);
    nvs_close(nvs);
    if (err == ESP_ERR_NVS_NOT_FOUND) {
        err = ESP_OK;
    } else if (err == ESP_OK) {
        if (size != sizeof(old) || old.version != 1 || old.kind > KEY_DK_RECORD ||
                old.len > KEY_BYTES || (old.kind == KEY_SELECT_ONLY && old.len) ||
                (old.selection != UNSET_BYTE && old.selection > 2) ||
                (old.preconnect != UNSET_BYTE && old.preconnect > 1)) {
            err = ESP_FAIL;
        } else if ((err = nvs_open("qcby_byd", NVS_READWRITE, &nvs)) == ESP_OK) {
            err = apply_image(nvs, &old);
            if (err == ESP_OK) err = finish_image(nvs);
            nvs_close(nvs);
        }
    }
    mbedtls_platform_zeroize(&old, sizeof(old));
    if (err == ESP_OK) atomic_store(&storage_ready, true);
    else storage_fault();
}

esp_err_t key_store_commit(key_record_t kind, const void *data, size_t size, int selection, int preconnect)
{
    if (!key_store_ready()) return ESP_FAIL;
    if (kind > KEY_DK_RECORD || size > KEY_BYTES || (size && (!data || kind == KEY_SELECT_ONLY)) ||
            selection < -1 || selection > 2 || preconnect < -1 || preconnect > 1) return ESP_ERR_INVALID_ARG;
    nvs_handle_t nvs;
    esp_err_t err = nvs_open("qcby_byd", NVS_READWRITE, &nvs);
    if (err != ESP_OK) return err;
    key_image_t old, next;
    err = read_image(nvs, kind, &old);
    if (err != ESP_OK) goto done;
    next = old;
    if (selection >= 0) next.selection = selection;
    if (preconnect >= 0) next.preconnect = preconnect;
    next.len = size;
    memset(next.bytes, 0, sizeof(next.bytes));
    if (size) memcpy(next.bytes, data, size);
    if (!memcmp(&old, &next, sizeof(old))) goto done;

    err = nvs_set_blob(nvs, UNDO_KEY, &old, sizeof(old));
    if (err == ESP_OK) err = nvs_commit(nvs);
    if (err != ESP_OK) {
        if (finish_image(nvs) != ESP_OK) storage_fault();
        goto done;
    }
    err = apply_image(nvs, &next);
    if (err == ESP_OK) err = finish_image(nvs);
    if (err != ESP_OK) {
        if (apply_image(nvs, &old) != ESP_OK || finish_image(nvs) != ESP_OK) storage_fault();
    }
done:
    mbedtls_platform_zeroize(&next, sizeof(next));
    mbedtls_platform_zeroize(&old, sizeof(old));
    nvs_close(nvs);
    return err;
}

// ASCII encoding is shared by both provisioning tools. The per-write random
// value prevents a stable fingerprint. This checks consistency, not identity
// or confidentiality of the local HTTP connection.
bool key_write_matches(const key_write_check_t *check, const char *family,
                       const uint8_t mac[6], uint8_t addr_type, const char *parameters,
                       const uint8_t *secret, size_t len)
{
    if (!check || !check->id[0]) return true; // earlier clients / partial web edits
    static const char hex[] = "0123456789abcdef";
    char message[192];
    uint8_t digest[32];
    int n = snprintf(message, sizeof(message), "qcby-key-v1|%s|%02X:%02X:%02X:%02X:%02X:%02X|%u|%s|",
                     family, mac[5], mac[4], mac[3], mac[2], mac[1], mac[0], addr_type, parameters);
    bool ok = false;
    if (n <= 0 || !len || len > 32 || (size_t)n + 2 * len >= sizeof(message)) goto done;
    for (size_t i = 0; i < len; ++i) {
        message[n++] = hex[secret[i] >> 4];
        message[n++] = hex[secret[i] & 15];
    }
    const mbedtls_md_info_t *md = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    if (!md || mbedtls_md_hmac(md, (const uint8_t *)check->id, 32,
                               (const uint8_t *)message, n, digest)) goto done;
    unsigned diff = 0;
    for (size_t i = 0; i < sizeof(digest); ++i) {
        diff |= hex[digest[i] >> 4] ^ check->tag[2*i];
        diff |= hex[digest[i] & 15] ^ check->tag[2*i + 1];
    }
    ok = diff == 0;
done:
    mbedtls_platform_zeroize(message, sizeof(message));
    mbedtls_platform_zeroize(digest, sizeof(digest));
    return ok;
}
#endif

#pragma once

#include "byd_legacy_ble.h"
#include "byd_legacy_crypto.h"
#include "esp_err.h"
#include "key_store.h"

#define BYD_SEED_SIZE 0

typedef struct {
    byd_legacy_mode_t mode;
    bool ready, has_seed, has_uid, has_pwd, preconnect;
    uint32_t config_revision;
    uint8_t car_addr_type;
    char car_mac[18];
} byd_legacy_config_status_t;

typedef struct {
    uint8_t car_mac[6]; // NimBLE byte order
    uint8_t car_addr_type;
    uint8_t uid11[11];
    uint8_t pwd14[14];
    uint8_t ka[20];
} byd_legacy_key_t;

typedef struct {
    uint16_t tx_handle, rx_handle, cccd_handle;
} byd_legacy_gatt_t;

void byd_legacy_store_init(void);
esp_err_t byd_legacy_set_car_addr_type(uint8_t addr_type);
esp_err_t byd_legacy_clear_gatt(void);
const char *byd_legacy_mode_name(byd_legacy_mode_t mode);
void byd_legacy_get_config(byd_legacy_config_status_t *out);
esp_err_t byd_legacy_update_config(char *body);
esp_err_t byd_legacy_update_checked(char *body, const key_write_check_t *check);
// Called with the legacy mutex held. The DK module owns the family selector.
esp_err_t byd_key_commit_legacy(const void *data, size_t len, int preconnect, bool activate);
esp_err_t byd_legacy_clear(bool seed, bool credentials);
esp_err_t byd_legacy_open_key(byd_legacy_key_t *key, bool manual_probe);
void byd_legacy_close_key(void);
// These operations are valid while the executor holds the open key.
bool byd_legacy_get_gatt(byd_legacy_gatt_t *out);
esp_err_t byd_legacy_save_gatt(const byd_legacy_gatt_t *handles);
void byd_legacy_mark_gatt_suspect(void);
bool byd_legacy_read_seed(const byd_legacy_key_t *key, uint16_t g2, uint8_t seed[16]);

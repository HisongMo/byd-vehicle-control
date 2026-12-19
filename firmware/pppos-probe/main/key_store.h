#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"

// All writes run under vehicle_operation + the BLE settings lock. The journal
// covers only one family, selection and preconnect; the other key is untouched.
typedef enum { KEY_SELECT_ONLY, KEY_LEGACY_RECORD, KEY_DK_RECORD } key_record_t;
void key_store_init(void);
bool key_store_ready(void);
esp_err_t key_store_commit(key_record_t kind, const void *data, size_t size,
                           int selection, int preconnect);

typedef struct {
    char id[33];        // random per POST, not a credential
    char tag[65];       // never stored, logged or included in any response
} key_write_check_t;

bool key_write_matches(const key_write_check_t *check, const char *family,
                       const uint8_t mac[6], uint8_t addr_type, const char *parameters,
                       const uint8_t *secret, size_t len);

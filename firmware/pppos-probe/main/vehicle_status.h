#pragma once

#include <stdbool.h>
#include "esp_netif.h"
#include "vehicle_control.h"

#define GATEWAY_SUBMIT_CANCELLED (-1)

typedef enum {
    STATUS_FRESH,
    STATUS_STALE,
    STATUS_UNAVAILABLE,
    STATUS_AUTH_REJECTED,
    STATUS_TRANSPORT_ERROR,
} vehicle_poll_result_t;

void vehicle_console_init(void);
void vehicle_console_handle_legacy(const char *line);
bool vehicle_console_handle_shortcut(char command);
void vehicle_console_set_shortcuts(bool enabled);
void vehicle_load_saved_token(void);
void vehicle_wait_for_token(void);
void vehicle_clear_token(void);
bool vehicle_has_token(void);
bool vehicle_apply_web_token(void);
int vehicle_console_command(unsigned ticks);
vehicle_poll_result_t vehicle_poll(esp_netif_t *ppp);
int vehicle_gateway_request(esp_netif_t *ppp, const char *url, const char *payload,
                            int timeout_ms, const vehicle_command_t *command, const char **json);
const char *vehicle_gateway_last_error(void);
void vehicle_gateway_reset(void);
void vehicle_parser_self_check(void);

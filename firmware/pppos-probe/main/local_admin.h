#pragma once

#include <stdbool.h>
#include <stdint.h>
#include "vehicle_control.h"

#define ADMIN_TOKEN_LENGTH 64

void local_admin_start(void);
void local_admin_network(const char *state);
void local_admin_result(const char *state);
void local_admin_token_applied(bool configured);
void local_admin_snapshot(const char *readings, int64_t reported_ms, bool stale);
bool local_admin_take_token(char token[ADMIN_TOKEN_LENGTH + 1]);
void local_admin_queue_token(const char token[ADMIN_TOKEN_LENGTH + 1]);
bool local_admin_take_refresh(void);
void local_admin_wait_work(uint32_t timeout_ms);
void local_admin_wake_work(void);
bool local_admin_valid_token(const char *token, unsigned length);
bool local_admin_submit_auto_control(const char *action, const ble_auto_request_t *automatic, const char **reject_reason);
bool local_admin_take_control(vehicle_command_t *command);
const char *local_admin_cloud_error(uint32_t token_revision);
void local_admin_control_channel(const char *channel, const char *family);
void local_admin_control_rejected(uint8_t code);
void local_admin_control_update(const char *state, const char *reason, bool pending);

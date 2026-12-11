#pragma once

#include <stdbool.h>
#include <stdint.h>
#include "esp_netif.h"
#include "ble_proximity.h"

#define VEHICLE_MODEM_DISABLED_REASON "modem_disabled"
#define VEHICLE_MODEM_DISABLED_MESSAGE "当前为纯蓝牙固件，未启用 4G 兜底"

typedef struct {
    char id[37];
    const char *action;
    const char *source;
    ble_auto_request_t automatic;
    uint32_t token_revision;
    int64_t queue_deadline_us;
} vehicle_command_t;

const char *vehicle_control_action(const char *action);
void vehicle_control_start(void);
void vehicle_control_wake(void);
void vehicle_control_set_cloud_online(bool online);
bool vehicle_control_service(esp_netif_t *ppp);
bool vehicle_control_take_reconnect(void);
void vehicle_control_token_changed(void);

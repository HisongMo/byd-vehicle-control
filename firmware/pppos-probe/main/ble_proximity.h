#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define BLE_ADDR_STR_LEN 17
#define BLE_NAME_MAX_LEN 64
#define BLE_IRK_LEN 16
#define BLE_MAX_BOUND_DEVICES 4

typedef struct {
    char mac[BLE_ADDR_STR_LEN + 1];
    char name[BLE_NAME_MAX_LEN + 1];
    uint8_t irk[BLE_IRK_LEN];
    uint8_t has_irk;
} ble_binding_t;

typedef struct {
    uint32_t magic;
    uint16_t version, count;
    ble_binding_t slots[BLE_MAX_BOUND_DEVICES];
} ble_devices_t;

typedef struct {
    uint32_t config_session;
    uint32_t presence_session;
    uint32_t approach_generation;
    bool signal_loss;
    bool lock;
    bool dk_auto_preconnect; // Snapshot for the DK unlock executor. No effect on locking.
    bool auto_unlock_ac; // Opt-in, only for the current approach.
    bool auto_unlock_ac_off; // Send AC off (0x04) right after AC on ack.
    uint8_t device;
    uint8_t retries; // Only definite pre-transmission failures can consume this budget.
    int64_t deadline_us;
    uint8_t power_cmd; // Zero skips the pre-lock step.
    uint8_t window_cmd; // Zero skips the post-lock step.
} ble_auto_request_t;

typedef struct {
    int rssi, near;
    int64_t age_ms; // -1 when there is no current phone sample.
    bool connected_sample;
} ble_unlock_sample_t;

#define BLE_DEFAULT_NEAR (-85)
#define BLE_DEFAULT_FAR (-90)
#define BLE_DEFAULT_COOLDOWN_SEC 30
#define BLE_DEFAULT_SIGNAL_TIMEOUT_SEC 45
#define BLE_SIGNAL_TIMEOUT_MIN_SEC 8
#define BLE_SIGNAL_TIMEOUT_MAX_SEC 300
#define BLE_DEFAULT_NEAR_SAMPLES 1
#define BLE_NEAR_SAMPLES_MIN 1
#define BLE_NEAR_SAMPLES_MAX 3

#define BLE_PROXIMITY_MIN_SAMPLES 3
#define BLE_PROXIMITY_HOLD_2_MS INT64_C(300)
#define BLE_PROXIMITY_HOLD_MS INT64_C(800)
#define BLE_PROXIMITY_RETRY_MS INT64_C(5000)
#define BLE_SIGNAL_RESUME_GRACE_MS INT64_C(1000) // two connected RSSI poll intervals
#define BLE_RETRY_SAMPLE_FRESH_MS INT64_C(1000)
#define BLE_AC_SAMPLE_FRESH_MS INT64_C(1000)
#define BLE_AC_SAMPLE_WAIT_MS 1000
#define BLE_SCAN_SIGNAL_TIMEOUT_MS INT64_C(12000)
#define BLE_SCAN_RESTART_AFTER_MS INT64_C(1000)

typedef enum {
    BLE_CROSSING_NONE = 0,
    BLE_CROSSING_NEAR = 1,
    BLE_CROSSING_FAR = 2,
} ble_crossing_t;

typedef struct {
    char address[BLE_ADDR_STR_LEN + 1];
    char name[BLE_NAME_MAX_LEN + 1];
    bool has_irk;
    uint8_t irk[BLE_IRK_LEN];
    bool auto_unlock;
    bool auto_lock;
    bool dry_run;
    bool dk_auto_preconnect;
    bool auto_unlock_ac;
    bool auto_unlock_ac_off;
    bool micro_enabled; // Opt-in, exclusive with proximity unlock.
    bool auto_lock_power_off;
    bool auto_lock_close_windows;
    uint8_t power_off_cmd;
    uint8_t close_window_cmd;
    int near;
    int far;
    int cooldown_seconds;
    int signal_timeout_seconds;
    int near_samples;
} ble_automation_config_t;

typedef struct {
    int near;
    int far;
    int near_samples;
    int64_t cooldown_ms;
    bool auto_unlock;
    bool auto_lock;
    ble_crossing_t stable;
    ble_crossing_t previous;
    ble_crossing_t candidate;
    int samples;
    int64_t since_ms;
    int64_t next_command_ms;
} ble_proximity_logic_t;

typedef struct {
    int64_t started_at_ms;
    int64_t seen_at_ms;
} ble_scan_recovery_t;

#define BLE_RSSI_WIN_SIZE 5

typedef struct {
    int8_t ring[BLE_RSSI_WIN_SIZE];
    uint8_t count;
    uint8_t head;
    int16_t ema_x10;
    int64_t last_ms;
    bool initialized;
} ble_rssi_filter_t;

typedef struct {
    // Opposite candidates are mutually exclusive. samples/since_ms count
    // consecutive packets and the first packet time for the active zone.
    ble_proximity_logic_t logic;
    ble_rssi_filter_t filter;
    bool visible;
    bool connected_sample;
    int rssi;
    int raw_rssi;
    int64_t last_seen_ms, timeout_base_ms;
} ble_presence_t;

int ble_device_find(const ble_devices_t *list, const char *mac, const uint8_t *irk);
int ble_device_put(ble_devices_t *list, const char *mac, const char *name, const uint8_t *irk);
void ble_rssi_filter_reset(ble_rssi_filter_t *f);
int ble_rssi_filter_push(ble_rssi_filter_t *f, int raw_rssi, int64_t now_ms);
void ble_presence_observe(ble_presence_t *p, const ble_automation_config_t *cfg, int rssi, int64_t now);
bool ble_any_near(const ble_presence_t *phones, unsigned count);

void ble_automation_config_defaults(ble_automation_config_t *config);
bool ble_automation_enabled(const ble_automation_config_t *config);
bool ble_normalize_address(const char *input, char output[BLE_ADDR_STR_LEN + 1]);
void ble_sanitize_name(const char *input, char output[BLE_NAME_MAX_LEN + 1], bool fallback_unnamed);
bool ble_validate_thresholds(int near, int far, int cooldown_seconds,
                             int signal_timeout_seconds, int near_samples);
bool ble_config_bind(ble_automation_config_t *config, const char *address, const char *name);
bool ble_config_bind_paired(ble_automation_config_t *config, const char *address,
                            const char *name, const uint8_t irk_le[BLE_IRK_LEN], bool has_irk);
bool ble_config_update(ble_automation_config_t *config, bool auto_unlock, bool auto_lock,
                       bool dry_run, int near, int far, int cooldown_seconds,
                       int signal_timeout_seconds, int near_samples);

const char *ble_classify_address(uint8_t addr_type, const uint8_t val_le[6]);
bool ble_rpa_matches_irk(const uint8_t rpa_le[6], const uint8_t irk_le[BLE_IRK_LEN]);

void ble_proximity_init(ble_proximity_logic_t *logic, int near, int far,
                        int cooldown_seconds, bool auto_unlock, bool auto_lock,
                        int near_samples);
ble_crossing_t ble_proximity_observe(ble_proximity_logic_t *logic, int rssi, int64_t now_ms);
void ble_proximity_retry_before_command(ble_proximity_logic_t *logic, ble_crossing_t event, int64_t now_ms);
int64_t ble_proximity_cooldown_seconds(const ble_proximity_logic_t *logic, int64_t now_ms);
bool ble_proximity_handled(const ble_proximity_logic_t *logic, ble_crossing_t zone);
void ble_proximity_signal_lost(ble_proximity_logic_t *logic);
void ble_proximity_reset_candidate(ble_proximity_logic_t *logic);
const char *ble_proximity_signal_detail(const ble_proximity_logic_t *logic, int rssi, int64_t now_ms);

void ble_scan_recovery_reset(ble_scan_recovery_t *recovery);
void ble_scan_recovery_started(ble_scan_recovery_t *recovery, int64_t now_ms);
void ble_scan_recovery_seen(ble_scan_recovery_t *recovery, int64_t now_ms);
bool ble_scan_recovery_missing(const ble_scan_recovery_t *recovery, int64_t now_ms, int64_t timeout_ms);
bool ble_scan_recovery_restart_due(const ble_scan_recovery_t *recovery, int64_t now_ms);

bool ble_proximity_self_check(void);

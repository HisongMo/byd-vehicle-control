#include "sdkconfig.h"

#if CONFIG_QCBY_VEHICLE_STATUS
#include "event_log.h"

#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "nvs.h"
#include "nvs_flash.h"

#define LOG_VALID_EPOCH_SEC INT64_C(1700000000)
#define LOG_NVS_MAGIC UINT32_C(0x514C4731)
#define LOG_NVS_VERSION UINT16_C(1)
#define LOG_PERSIST_MSG_MAX 96

typedef struct {
    int64_t epoch_ms;
    char tag[EVENT_LOG_TAG_MAX];
    char level;
    char msg[LOG_PERSIST_MSG_MAX];
} persist_entry_t;

typedef struct {
    uint32_t magic;
    uint16_t version;
    uint16_t count;
    uint16_t head;
    persist_entry_t entries[EVENT_LOG_PERSIST_CAPACITY];
} persist_log_blob_t;

typedef struct {
    uint32_t magic;
    uint16_t version;
    uint16_t count;
    uint16_t head;
    persist_entry_t entries[EVENT_LOG_ERROR_PERSIST_CAPACITY];
} persist_err_blob_t;

static SemaphoreHandle_t log_mutex;
static event_log_entry_t ring[EVENT_LOG_CAPACITY];
static size_t head;
static size_t count;
static uint32_t next_seq = 1;

static nvs_handle_t log_nvs;
static bool have_nvs;
static persist_log_blob_t persisted;
static persist_err_blob_t persisted_err;

static void append_ram_locked(int64_t mono_ms, int64_t epoch_ms, bool prev_boot,
                              const char *tag, char level, const char *msg)
{
    event_log_entry_t *slot = &ring[head];
    slot->seq = next_seq++;
    slot->mono_ms = mono_ms;
    slot->epoch_ms = epoch_ms;
    slot->prev_boot = prev_boot;
    strlcpy(slot->tag, tag ? tag : "sys", sizeof(slot->tag));
    slot->level = (level == 'W' || level == 'E') ? level : 'I';
    strlcpy(slot->msg, msg ? msg : "", sizeof(slot->msg));
    head = (head + 1) % EVENT_LOG_CAPACITY;
    if (count < EVENT_LOG_CAPACITY) {
        count++;
    }
}

void event_log_init(void)
{
    if (!log_mutex) {
        log_mutex = xSemaphoreCreateMutex();
        configASSERT(log_mutex);
    }
    esp_err_t err = nvs_flash_init();
    have_nvs = (err == ESP_OK) && (nvs_open("qcby_log", NVS_READWRITE, &log_nvs) == ESP_OK);

    memset(&persisted, 0, sizeof(persisted));
    persisted.magic = LOG_NVS_MAGIC;
    persisted.version = LOG_NVS_VERSION;
    memset(&persisted_err, 0, sizeof(persisted_err));
    persisted_err.magic = LOG_NVS_MAGIC;
    persisted_err.version = LOG_NVS_VERSION;
    if (!have_nvs) return;

    size_t size = sizeof(persisted);
    if (nvs_get_blob(log_nvs, "crit", &persisted, &size) != ESP_OK ||
            size != sizeof(persisted) ||
            persisted.magic != LOG_NVS_MAGIC ||
            persisted.version != LOG_NVS_VERSION ||
            persisted.count > EVENT_LOG_PERSIST_CAPACITY ||
            persisted.head >= EVENT_LOG_PERSIST_CAPACITY) {
        memset(&persisted, 0, sizeof(persisted));
        persisted.magic = LOG_NVS_MAGIC;
        persisted.version = LOG_NVS_VERSION;
    }

    size = sizeof(persisted_err);
    if (nvs_get_blob(log_nvs, "err", &persisted_err, &size) != ESP_OK ||
            size != sizeof(persisted_err) ||
            persisted_err.magic != LOG_NVS_MAGIC ||
            persisted_err.version != LOG_NVS_VERSION ||
            persisted_err.count > EVENT_LOG_ERROR_PERSIST_CAPACITY ||
            persisted_err.head >= EVENT_LOG_ERROR_PERSIST_CAPACITY) {
        memset(&persisted_err, 0, sizeof(persisted_err));
        persisted_err.magic = LOG_NVS_MAGIC;
        persisted_err.version = LOG_NVS_VERSION;
    }

    // Seed RAM ring chronologically by merging persisted routine critical logs
    // and dedicated error/warning logs (both rings are internally chronological).
    xSemaphoreTake(log_mutex, portMAX_DELAY);
    size_t c_start = (persisted.head + EVENT_LOG_PERSIST_CAPACITY - persisted.count) % EVENT_LOG_PERSIST_CAPACITY;
    size_t e_start = (persisted_err.head + EVENT_LOG_ERROR_PERSIST_CAPACITY - persisted_err.count) % EVENT_LOG_ERROR_PERSIST_CAPACITY;
    size_t ci = 0, ei = 0;
    while (ci < persisted.count || ei < persisted_err.count) {
        persist_entry_t *pick = NULL;
        if (ci < persisted.count && ei < persisted_err.count) {
            persist_entry_t *ce = &persisted.entries[(c_start + ci) % EVENT_LOG_PERSIST_CAPACITY];
            persist_entry_t *ee = &persisted_err.entries[(e_start + ei) % EVENT_LOG_ERROR_PERSIST_CAPACITY];
            if (ee->epoch_ms > 0 && (ce->epoch_ms == 0 || ee->epoch_ms <= ce->epoch_ms)) {
                pick = ee;
                ei++;
            } else {
                pick = ce;
                ci++;
            }
        } else if (ei < persisted_err.count) {
            pick = &persisted_err.entries[(e_start + ei++) % EVENT_LOG_ERROR_PERSIST_CAPACITY];
        } else {
            pick = &persisted.entries[(c_start + ci++) % EVENT_LOG_PERSIST_CAPACITY];
        }
        pick->tag[sizeof(pick->tag) - 1] = '\0';
        pick->msg[sizeof(pick->msg) - 1] = '\0';
        append_ram_locked(0, pick->epoch_ms, true, pick->tag, pick->level, pick->msg);
    }
    xSemaphoreGive(log_mutex);
}

static void add_internal(bool critical, const char *tag, char level, const char *fmt, va_list args)
{
    if (!log_mutex) return;
    char msg[EVENT_LOG_MSG_MAX];
    vsnprintf(msg, sizeof(msg), fmt, args);

    for (size_t i = 0; msg[i]; ++i) {
        if ((unsigned char)msg[i] < 32 || msg[i] == 127) {
            msg[i] = ' ';
        }
    }

    int64_t mono_ms = esp_timer_get_time() / 1000;
    time_t now = time(NULL);
    int64_t epoch_ms = now >= LOG_VALID_EPOCH_SEC ? (int64_t)now * 1000 : 0;
    char norm_level = (level == 'W' || level == 'E') ? level : 'I';

    xSemaphoreTake(log_mutex, portMAX_DELAY);
    append_ram_locked(mono_ms, epoch_ms, false, tag, norm_level, msg);
    if (critical && have_nvs) {
        if (norm_level == 'W' || norm_level == 'E') {
            persist_entry_t *p = &persisted_err.entries[persisted_err.head];
            p->epoch_ms = epoch_ms;
            strlcpy(p->tag, tag ? tag : "sys", sizeof(p->tag));
            p->level = norm_level;
            strlcpy(p->msg, msg, sizeof(p->msg));
            persisted_err.head = (uint16_t)((persisted_err.head + 1) % EVENT_LOG_ERROR_PERSIST_CAPACITY);
            if (persisted_err.count < EVENT_LOG_ERROR_PERSIST_CAPACITY) {
                persisted_err.count++;
            }
            if (nvs_set_blob(log_nvs, "err", &persisted_err, sizeof(persisted_err)) == ESP_OK) {
                nvs_commit(log_nvs);
            }
        } else {
            persist_entry_t *p = &persisted.entries[persisted.head];
            p->epoch_ms = epoch_ms;
            strlcpy(p->tag, tag ? tag : "sys", sizeof(p->tag));
            p->level = norm_level;
            strlcpy(p->msg, msg, sizeof(p->msg));
            persisted.head = (uint16_t)((persisted.head + 1) % EVENT_LOG_PERSIST_CAPACITY);
            if (persisted.count < EVENT_LOG_PERSIST_CAPACITY) {
                persisted.count++;
            }
            if (nvs_set_blob(log_nvs, "crit", &persisted, sizeof(persisted)) == ESP_OK) {
                nvs_commit(log_nvs);
            }
        }
    }
    xSemaphoreGive(log_mutex);
}

void event_log_add(const char *tag, char level, const char *fmt, ...)
{
    va_list args;
    va_start(args, fmt);
    add_internal(false, tag, level, fmt, args);
    va_end(args);
}

void event_log_add_critical(const char *tag, char level, const char *fmt, ...)
{
    va_list args;
    va_start(args, fmt);
    add_internal(true, tag, level, fmt, args);
    va_end(args);
}

size_t event_log_window(uint32_t *latest_seq)
{
    *latest_seq = 0;
    if (!log_mutex) return 0;
    xSemaphoreTake(log_mutex, portMAX_DELAY);
    *latest_seq = next_seq - 1;
    size_t available = count;
    xSemaphoreGive(log_mutex);
    return available;
}

bool event_log_read(uint32_t seq, event_log_entry_t *out)
{
    if (!log_mutex) return false;
    xSemaphoreTake(log_mutex, portMAX_DELAY);
    uint32_t distance = next_seq - 1 - seq;
    bool available = distance < count;
    if (available) {
        size_t idx = (head + EVENT_LOG_CAPACITY - 1 - distance) % EVENT_LOG_CAPACITY;
        *out = ring[idx];
    }
    xSemaphoreGive(log_mutex);
    return available;
}

void event_log_clear(void)
{
    if (!log_mutex) return;
    xSemaphoreTake(log_mutex, portMAX_DELAY);
    head = 0;
    count = 0;
    persisted.head = 0;
    persisted.count = 0;
    persisted_err.head = 0;
    persisted_err.count = 0;
    if (have_nvs) {
        nvs_erase_key(log_nvs, "crit");
        nvs_erase_key(log_nvs, "err");
        nvs_commit(log_nvs);
    }
    xSemaphoreGive(log_mutex);
    event_log_add("sys", 'I', "日志已清空");
}
#endif

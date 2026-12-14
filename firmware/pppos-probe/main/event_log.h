#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define EVENT_LOG_CAPACITY 120
#define EVENT_LOG_PERSIST_CAPACITY 20
#define EVENT_LOG_ERROR_PERSIST_CAPACITY 15
#define EVENT_LOG_TAG_MAX 10
#define EVENT_LOG_MSG_MAX 112

typedef struct {
    int64_t mono_ms;
    int64_t epoch_ms;
    uint32_t seq;
    bool prev_boot;
    char tag[EVENT_LOG_TAG_MAX];
    char level;
    char msg[EVENT_LOG_MSG_MAX];
} event_log_entry_t;

void event_log_init(void);
void event_log_add(const char *tag, char level, const char *fmt, ...) __attribute__((format(printf, 3, 4)));
void event_log_add_critical(const char *tag, char level, const char *fmt, ...) __attribute__((format(printf, 3, 4)));
size_t event_log_window(uint32_t *latest_seq);
bool event_log_read(uint32_t seq, event_log_entry_t *out);
void event_log_clear(void);

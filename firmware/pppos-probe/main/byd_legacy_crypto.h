#pragma once

#include <stdbool.h>
#include <stdint.h>

typedef struct {
    uint32_t w1, w2, c3;
    uint32_t basis[16];
} byd_legacy_seed_words_t;

void byd_legacy_derive_seed(const uint8_t w0[4], const byd_legacy_seed_words_t *words,
                            uint16_t g2, uint8_t seed[16]);
void byd_transform16(const uint8_t in[16], const uint8_t seed[16], uint8_t out[16]);
void byd_build_uid_frame(const uint8_t uid11[11], const uint8_t seed[16], uint8_t out[20]);
void byd_build_pwd_frame(const uint8_t pwd14[14], const uint8_t seed[16], uint8_t out[20]);
void byd_build_ctrl_frame(uint8_t cmd, uint16_t counter, const uint8_t uid11[11],
                          const uint8_t pwd14[14], const uint8_t seed[16], uint8_t out[20]);
bool byd_legacy_selftest(void);

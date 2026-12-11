#include "byd_legacy_crypto.h"

#include <string.h>

#include "byd_legacy_frames.h"

static uint32_t read_be32(const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}

static uint32_t read_le32(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static void write_be32(uint8_t *p, uint32_t word)
{
    for (unsigned i = 0; i < 4; ++i) p[i] = (uint8_t)(word >> (24 - i * 8));
}

static void write_le32(uint8_t *p, uint32_t word)
{
    for (unsigned i = 0; i < 4; ++i) p[i] = (uint8_t)(word >> (i * 8));
}

void byd_legacy_derive_seed(const uint8_t w0[4], const byd_legacy_seed_words_t *words,
                            uint16_t g2, uint8_t seed[16])
{
    uint32_t a3 = words->c3;
    for (unsigned i = 0; i < 16; ++i) {
        if (g2 & (1u << i)) a3 ^= words->basis[i];
    }
    memcpy(seed, w0, 4);
    write_le32(seed + 4, words->w1);
    write_le32(seed + 8, words->w2);
    write_le32(seed + 12, a3);
}

static void tea_encrypt(uint32_t *a, uint32_t *b, const uint32_t key[4])
{
    uint32_t sum = 0;
    for (unsigned i = 0; i < 4; ++i) {
        sum += UINT32_C(0x9e3779b9);
        *a += ((*b << 4) + key[0]) ^ (*b + sum) ^ ((*b >> 5) + key[1]);
        *b += ((*a << 4) + key[2]) ^ (*a + sum) ^ ((*a >> 5) + key[3]);
    }
}

void byd_transform16(const uint8_t in[16], const uint8_t seed[16], uint8_t out[16])
{
    uint32_t key[4];
    for (unsigned i = 0; i < 4; ++i) key[i] = read_le32(seed + i * 4);
    uint32_t a = ~read_be32(in), b = ~read_be32(in + 4);
    tea_encrypt(&a, &b, key);
    uint32_t c = a ^ read_be32(in + 8), d = b ^ read_be32(in + 12);
    tea_encrypt(&c, &d, key);
    write_be32(out, a);
    write_be32(out + 4, b);
    write_be32(out + 8, c);
    write_be32(out + 12, d);
}

static void seal_frame(uint8_t out[20], const uint8_t seed[16])
{
    out[0] = 0x5b;
    out[1] = 0xb5;
    out[17] = byd_crc8(out, 17);
    out[18] = 0xf5;
    out[19] = 0xfa;
    byd_transform16(out + 2, seed, out + 2);
}

void byd_build_uid_frame(const uint8_t uid11[11], const uint8_t seed[16], uint8_t out[20])
{
    out[2] = 0xe1;
    memcpy(out + 3, uid11, 11);
    memset(out + 14, 0xff, 3);
    seal_frame(out, seed);
}

void byd_build_pwd_frame(const uint8_t pwd14[14], const uint8_t seed[16], uint8_t out[20])
{
    out[2] = 0xe2;
    memcpy(out + 3, pwd14, 14);
    seal_frame(out, seed);
}

void byd_build_ctrl_frame(uint8_t cmd, uint16_t counter, const uint8_t uid11[11],
                          const uint8_t pwd14[14], const uint8_t seed[16], uint8_t out[20])
{
    out[2] = 0xe5;
    out[3] = cmd;
    out[4] = (uint8_t)(counter >> 8);
    out[5] = (uint8_t)counter;
    out[6] = cmd == 0x03 ? 0 : 0xff;
    memset(out + 7, 0xff, 6);
    uint8_t credentials[25];
    memcpy(credentials, uid11, 11);
    memcpy(credentials + 11, pwd14, 14);
    write_be32(out + 13, byd_crc32(credentials, sizeof(credentials)));
    memset(credentials, 0, sizeof(credentials));
    seal_frame(out, seed);
}

bool byd_legacy_selftest(void)
{
    static const uint8_t text[] = "123456789";
    const byd_legacy_seed_words_t words = {
        .w1 = 0x08070605, .w2 = 0x0c0b0a09, .c3 = 0x100e0f0d,
        .basis = {[0] = 0x00010000, [15] = 0x00000100},
    };
    const uint8_t w0[] = {1, 2, 3, 4};
    uint8_t seed[16], input[16], result[16];
    for (uint8_t i = 0; i < 16; ++i) input[i] = i + 1;
    byd_legacy_derive_seed(w0, &words, 0x8001, seed);
    if (memcmp(seed, input, sizeof(seed)) != 0) return false;
    byd_transform16(input, seed, result);
    const uint8_t expected[16] = {
        0x8a, 0x4a, 0xc4, 0xd1, 0x46, 0x4d, 0x19, 0x9d,
        0x48, 0x09, 0x95, 0x2e, 0x3b, 0x81, 0xb6, 0xb7,
    };
    return byd_crc8(text, sizeof(text) - 1) == 0xf4 &&
           byd_crc32(text, sizeof(text) - 1) == UINT32_C(0xcbf43926) &&
           memcmp(result, expected, sizeof(result)) == 0;
}

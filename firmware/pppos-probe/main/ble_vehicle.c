#include "ble_vehicle.h"

#ifdef ESP_PLATFORM
#include "freertos/FreeRTOS.h"
static portMUX_TYPE mux = portMUX_INITIALIZER_UNLOCKED;
#define ENTER() portENTER_CRITICAL(&mux)
#define LEAVE() portEXIT_CRITICAL(&mux)
#else
// Deterministic single-threaded host replay.
#define ENTER() ((void)0)
#define LEAVE() ((void)0)
#endif

// Fixed-size RAM only. Notification callbacks must not allocate, log, wait on
// the control queue or persist any bytes from the vehicle.
static car_view_t current = {.lock = CAR_UNKNOWN};

static micro_view_t micro;

void ble_micro_clear(void)
{
    ENTER();
    micro = (micro_view_t){0};
    LEAVE();
}

void ble_micro_view(micro_view_t *out)
{
    ENTER();
    *out = micro;
    LEAVE();
}

static bool observing_link(uintptr_t link)
{
    return link && micro.state == MICRO_LISTENING && !micro.dropped && micro.link == link &&
           current.connected && current.link == link && current.dk == micro.dk;
}

bool ble_micro_listening(uintptr_t link)
{
    ENTER();
    bool active = observing_link(link);
    LEAVE();
    return active;
}

bool ble_micro_listen(uintptr_t link, bool dk, int64_t phone_at, int64_t now, bool resume)
{
    ENTER();
    bool ok = phone_at > 0 && link && current.link == link && current.connected &&
              current.dk == dk && now >= current.auth_at;
    if (resume) {
        ok = ok && micro.state == MICRO_RECONNECTING && micro.link != link &&
             micro.dk == dk && micro.phone_at == phone_at && now < micro.pressed_at + MICRO_ACTION_MS;
    } else ok = ok && micro.state == MICRO_IDLE;
    if (ok) {
        if (!resume) micro = (micro_view_t){.phone_at = phone_at, .dk = dk, .candidate = CAR_UNKNOWN};
        else {
            micro.resumed = true;
            micro.second_at = now;
            micro.dropped = micro.subscribed = micro.lock_sent = false;
            micro.reason = 0;
        }
        micro.link = link;
        micro.state = MICRO_LISTENING;
    }
    LEAVE();
    return ok;
}

void ble_micro_submitted(uintptr_t link, uint8_t type, bool sent, int64_t now)
{
    ENTER();
    if (observing_link(link)) {
        if (type == CAR_PRIMARY) micro.subscribed = sent;
        if (type == CAR_LOCK && !micro.lock_sent) {
            micro.lock_sent = sent;
            micro.after = now;
        }
    }
    LEAVE();
}

static bool ready_locked(int64_t now)
{
    return observing_link(micro.link) && !micro.resumed && !micro.pressed_at &&
           micro.subscribed && micro.lock_sent && micro.released_at > 0 &&
           now >= micro.released_at && now - micro.released_at <= MICRO_GAP_MS &&
           ble_vehicle_stable(&current, micro.after, now) && now - current.received_at <= CAR_PAIR_MS;
}

bool ble_micro_ready(int64_t now)
{
    ENTER();
    bool ok = ready_locked(now);
    LEAVE();
    return ok;
}

// A high first sample, held button, placeholder, stale baseline or disconnect
// cannot manufacture a press. Freeze the pre-press lock and the direction once.
static void observe_switch(const uint8_t *p, int64_t now)
{
    if (!micro.subscribed || micro.resumed || micro.pressed_at || now < micro.released_at) return;
    bool empty = true;
    for (unsigned i = 1; i < 15; ++i) empty &= p[i] == 0;
    if (!empty && p[7] == 0) {
        micro.released_at = now;
        return;
    }
    if (p[7] == 1 && ready_locked(now) && now > micro.released_at && now > current.received_at) {
        micro.pressed_at = now;
        micro.lock_at = current.received_at;
        micro.candidate = current.lock;
    }
    micro.released_at = 0;
}

bool ble_micro_wake_needed(uintptr_t link, uint8_t type)
{
    ENTER();
    bool wake = observing_link(link) && micro.pressed_at &&
                (type == CAR_PRIMARY || (type == CAR_LOCK && micro.resumed));
    LEAVE();
    return wake;
}

void ble_micro_disconnected(uintptr_t link, int reason, int64_t now)
{
    ENTER();
    if (observing_link(link) && now >= micro.pressed_at) {
        micro.dropped = true;
        micro.reason = reason;
    }
    LEAVE();
}

void ble_micro_receipt(bool resend, micro_receipt_t receipt)
{
    ENTER();
    if (!resend && micro.claimed) micro.first_receipt = receipt;
    LEAVE();
}

static bool valid_press(int64_t now)
{
    return micro.pressed_at > 0 && micro.candidate != CAR_UNKNOWN && !micro.changed_after &&
           now >= micro.pressed_at && now - micro.pressed_at < MICRO_ACTION_MS;
}

bool ble_micro_resume(int64_t now, bool verify)
{
    ENTER();
    bool ok = micro.state == MICRO_LISTENING && micro.dropped && !micro.resumed &&
              valid_press(now) && (verify ? micro.claimed && micro.fast_write : !micro.claimed);
    if (ok) {
        micro.verifying = verify;
        micro.state = MICRO_RECONNECTING;
    }
    LEAVE();
    return ok;
}

bool ble_micro_repeat_lock(uintptr_t link, int64_t now)
{
    ENTER();
    bool retry = observing_link(link) && micro.resumed && !micro.lock_repeated &&
        micro.lock_sent && current.received_at <= micro.after &&
        now >= micro.second_at + MICRO_LOCK_RECHECK_MS && valid_press(now);
    if (retry) micro.lock_repeated = true;
    LEAVE();
    return retry;
}

void ble_vehicle_begin(uintptr_t link, bool dk, int64_t now)
{
    ENTER();
    current = (car_view_t){.link = link, .connected = link != 0, .dk = dk,
                           .auth_at = now, .lock = CAR_UNKNOWN};
    LEAVE();
}

void ble_vehicle_reset(void)
{
    ble_vehicle_begin(0, false, 0);
}

void ble_vehicle_end(uintptr_t link)
{
    ENTER();
    if (current.link == link) current.connected = false;
    LEAVE();
}

void ble_vehicle_view(car_view_t *view)
{
    ENTER();
    *view = current;
    LEAVE();
}

// A reused session can already contain two good reports. A subsequent read
// or acknowledged action needs its own observations, including on the UI.
void ble_vehicle_after(uintptr_t link, int64_t boundary)
{
    ENTER();
    if (current.link == link && current.connected) {
        if (current.received_at <= boundary) {
            current.received_at = 0;
            current.lock = CAR_UNKNOWN;
        }
        if (current.previous_at <= boundary) current.previous_at = 0;
    }
    LEAVE();
}

void ble_vehicle_submitted(uintptr_t link, bool written)
{
    ENTER();
    if (current.link == link && current.connected) {
        if (written) ++current.subscriptions;
        else ++current.write_failures;
    }
    LEAVE();
}

static int decode_lock(const uint8_t *p)
{
    // All-zero sleep data can look like an otherwise valid locked report.
    if (p[1] == 0x3f || p[1] == 0x01 || p[1] == 0xff) return CAR_UNKNOWN;
    bool empty = true;
    for (size_t i = 1; i < 15; ++i) empty &= p[i] == 0;
    if (empty) return CAR_UNKNOWN;
    if (p[2] == 0x00 || p[2] == 0x10) return CAR_LOCKED;
    if (p[2] == 0x0f) return CAR_UNLOCKED;
    // 0xff may be a missing field even on cars which use it for unlock.
    return CAR_UNKNOWN;
}

// One contradictory report, including before the new subscription, vetoes
// the retry permanently. Only spaced reports on the new link count toward it.
static void observe_after_press(uintptr_t link, int value, int64_t now)
{
    if (!micro.pressed_at || micro.resend_claimed) return;
    if (micro.state == MICRO_RECONNECTING && value != micro.candidate) {
        if (micro.verifying) micro.resend_blocked = true;
        else micro.changed_after = true;
    }
    if (!observing_link(link)) return;
    if (!micro.claimed) {
        if (value == CAR_UNKNOWN) micro.invalid_after = true;
        else if (value != micro.candidate) micro.changed_after = true;
        return;
    }
    if (value != micro.candidate) micro.resend_blocked = true;
    if (!micro.verifying || !micro.resumed || !micro.lock_sent || now <= micro.after ||
        micro.resend_blocked) return;
    int64_t gap = now - micro.resend_sample_at;
    if (gap > CAR_PAIR_MS) micro.resend_samples = 0;
    if (!micro.resend_samples || gap >= CAR_STABLE_MS) {
        if (micro.resend_samples < MICRO_RESEND_SAMPLES) ++micro.resend_samples;
        micro.resend_sample_at = now;
    }
}

bool ble_vehicle_feed(uintptr_t link, const uint8_t *p, size_t len, int64_t now)
{
    if (!p || len != 15) return false;
    if (p[0] == CAR_PRIMARY) {
        ENTER();
        bool observing = observing_link(link);
        if (observing) observe_switch(p, now);
        LEAVE();
        return observing;
    }
    if (p[0] != CAR_LOCK) return false;
    int value = decode_lock(p);
    ENTER();
    if (current.connected && current.link == link && now >= current.auth_at && now >= current.received_at) {
        ++current.frames;
        if (value == CAR_UNKNOWN) ++current.ignored;
        if (value < 0 || current.lock != value || now - current.received_at > CAR_PAIR_MS) {
            current.previous_at = 0;
        } else if (now - current.received_at >= CAR_STABLE_MS) {
            current.previous_at = current.received_at;
        }
        current.received_at = now;
        current.lock = value;
        observe_after_press(link, value, now);
    }
    LEAVE();
    return true;
}

bool ble_vehicle_stable(const car_view_t *v, int64_t after, int64_t now)
{
    return v->link && v->lock != CAR_UNKNOWN && v->received_at <= now &&
           now - v->received_at <= CAR_FRESH_MS &&
           v->previous_at > after && v->previous_at >= v->auth_at &&
           v->received_at - v->previous_at >= CAR_STABLE_MS &&
           v->received_at - v->previous_at <= CAR_PAIR_MS;
}

car_verdict_t ble_vehicle_check(const car_view_t *v, uintptr_t link, bool lock, int64_t after, int64_t now)
{
    if (!link || v->link != link || !v->connected || after < v->auth_at ||
        !ble_vehicle_stable(v, after, now) || now - v->received_at > CAR_PAIR_MS)
        return CAR_UNVERIFIED;
    return v->lock == (int)lock ? CAR_MATCH : CAR_OPPOSITE;
}

// The worker previews, then the BLE host independently consumes the claim
// immediately before writing. No retry can change the original direction.
car_verdict_t ble_micro_recheck(uintptr_t link, bool lock, int64_t phone_at, int64_t now, bool claim)
{
    ENTER();
    car_verdict_t result = CAR_UNVERIFIED;
    if (observing_link(link) && phone_at == micro.phone_at && valid_press(now) &&
        !micro.claimed && micro.lock_sent && lock == (micro.candidate == CAR_UNLOCKED)) {
        bool fast = !micro.resumed && !micro.invalid_after &&
                    now - micro.pressed_at < MICRO_FAST_WINDOW_MS &&
                    now - micro.lock_at <= MICRO_FAST_SAMPLE_MS;
        int64_t after = micro.resumed || fast ? micro.after : micro.pressed_at;
        result = ble_vehicle_check(&current, link, !lock, after, now);
        if (claim && result == CAR_MATCH) {
            micro.claimed = true;
            micro.fast_write = fast;
        }
    }
    LEAVE();
    return result;
}

bool ble_micro_can_resend(uintptr_t link, bool lock, int64_t phone_at, int64_t now, bool claim)
{
    ENTER();
    bool ok = observing_link(link) && micro.verifying && micro.resumed && micro.claimed &&
        micro.fast_write && !micro.resend_claimed && !micro.resend_blocked && micro.lock_sent &&
        (micro.first_receipt == MICRO_RECEIPT_ACK || micro.first_receipt == MICRO_RECEIPT_MISSING) &&
        !micro.invalid_after && phone_at > 0 && phone_at == micro.phone_at && valid_press(now) &&
        now >= micro.second_at && now - micro.second_at < MICRO_VERIFY_MS &&
        lock == (micro.candidate == CAR_UNLOCKED) && micro.resend_samples >= MICRO_RESEND_SAMPLES &&
        now >= micro.resend_sample_at && now - micro.resend_sample_at <= MICRO_FAST_SAMPLE_MS &&
        ble_vehicle_check(&current, link, !lock, micro.after, now) == CAR_MATCH;
    if (ok && claim) micro.resend_claimed = true;
    LEAVE();
    return ok;
}

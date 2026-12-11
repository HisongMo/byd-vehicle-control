#include "sdkconfig.h"

#if CONFIG_QCBY_VEHICLE_STATUS
#include "freertos/FreeRTOS.h"
#include "vehicle_operation.h"

static portMUX_TYPE lock = portMUX_INITIALIZER_UNLOCKED;
static vehicle_operation_t owner;

vehicle_operation_t vehicle_operation_try_acquire(vehicle_operation_t operation)
{
    portENTER_CRITICAL(&lock);
    vehicle_operation_t previous = owner;
    if (previous == VEHICLE_OP_IDLE) owner = operation;
    portEXIT_CRITICAL(&lock);
    return previous;
}

vehicle_operation_t vehicle_operation_current(void)
{
    portENTER_CRITICAL(&lock);
    vehicle_operation_t current = owner;
    portEXIT_CRITICAL(&lock);
    return current;
}

void vehicle_operation_release(vehicle_operation_t operation)
{
    portENTER_CRITICAL(&lock);
    configASSERT(owner == operation);
    owner = VEHICLE_OP_IDLE;
    portEXIT_CRITICAL(&lock);
}
#endif

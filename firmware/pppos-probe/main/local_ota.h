#pragma once

#include "esp_err.h"
#include "sdkconfig.h"

esp_err_t local_ota_confirm_running(void);

#if CONFIG_QCBY_VEHICLE_STATUS
#include "esp_http_server.h"
#include "esp_partition.h"

void local_ota_set_ready(void);
bool local_ota_ready(void);
bool local_ota_busy(void);
const esp_partition_t *local_ota_target(const esp_partition_t *running);
esp_err_t local_ota_seed(httpd_req_t *req);
esp_err_t local_ota_upload(httpd_req_t *req);
esp_err_t local_legacy_response(httpd_req_t *req, esp_err_t err, const uint8_t *digest);
#endif

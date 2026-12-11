#pragma once

#include <stdbool.h>
#include "cJSON.h"
#include "esp_http_server.h"

typedef enum { ACCESS_DENIED, ACCESS_HOTSPOT, ACCESS_LAN } access_t;

void local_http_init(void);
esp_err_t local_http_accept(httpd_handle_t server, int socket);
access_t local_http_authorize(httpd_req_t *req, bool hotspot_required);
void local_http_headers(httpd_req_t *req);
esp_err_t local_http_json(httpd_req_t *req, cJSON *root);
esp_err_t local_http_recv_body(httpd_req_t *req, char *buffer, size_t max_size, size_t *out_len);
esp_err_t local_http_error(httpd_req_t *req, const char *status, const char *message, bool close);
esp_err_t local_http_reject(httpd_req_t *req, httpd_err_code_t code, const char *message);

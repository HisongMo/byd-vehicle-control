#include "sdkconfig.h"

#if CONFIG_QCBY_VEHICLE_STATUS
#include <stdio.h>
#include <string.h>

#include "local_http.h"
#include "local_wifi.h"
#include "lwip/sockets.h"
#include "mbedtls/base64.h"

static char lan_auth[48];
static uint32_t ipv4_address(const struct sockaddr_storage *address)
{
    if (address->ss_family == AF_INET) {
        return ((const struct sockaddr_in *)address)->sin_addr.s_addr;
    }
#if CONFIG_LWIP_IPV6
    if (address->ss_family == AF_INET6) {
        const struct in6_addr *v6 = &((const struct sockaddr_in6 *)address)->sin6_addr;
        if (IN6_IS_ADDR_V4MAPPED(v6)) {
            uint32_t result;
            memcpy(&result, v6->s6_addr + 12, sizeof(result));
            return result;
        }
    }
#endif
    return 0;
}

static access_t access_interface(int socket, char local_ip[16])
{
    struct sockaddr_storage local, peer;
    socklen_t size = sizeof(local);
    if (getsockname(socket, (struct sockaddr *)&local, &size) != 0) return ACCESS_DENIED;
    size = sizeof(peer);
    if (getpeername(socket, (struct sockaddr *)&peer, &size) != 0) return ACCESS_DENIED;
    uint32_t destination = ipv4_address(&local);
    uint32_t source = ipv4_address(&peer);
    if (!source || !destination) return ACCESS_DENIED;
    uint32_t ap = inet_addr(ADMIN_IP);
    uint32_t ap_mask = inet_addr("255.255.255.0");
    if (destination == ap && (source & ap_mask) == (ap & ap_mask)) {
        strlcpy(local_ip, ADMIN_IP, 16);
        return ACCESS_HOTSPOT;
    }
    local_wifi_status_t wifi;
    local_wifi_status(&wifi);
    uint32_t mask = wifi.station.netmask.addr;
    if (destination == wifi.station.ip.addr && mask && (source & mask) == (destination & mask)) {
        struct in_addr address = { .s_addr = destination };
        if (inet_ntop(AF_INET, &address, local_ip, 16)) return ACCESS_LAN;
    }
    return ACCESS_DENIED;
}

esp_err_t local_http_accept(httpd_handle_t server, int socket)
{
    char address[16];
    return access_interface(socket, address) == ACCESS_DENIED ? ESP_FAIL : ESP_OK;
}

static bool check_basic_auth(httpd_req_t *req)
{
    char received[sizeof(lan_auth)] = {0};
    if (httpd_req_get_hdr_value_str(req, "Authorization", received, sizeof(received)) != ESP_OK)
        return false;
    unsigned difference = 0;
    for (size_t i = 0; i < sizeof(lan_auth); ++i)
        difference |= (unsigned char)(received[i] ^ lan_auth[i]);
    return difference == 0;
}

static bool local_origin(httpd_req_t *req, const char *address, const char *with_port)
{
    char origin[28];
    esp_err_t err = httpd_req_get_hdr_value_str(req, "Origin", origin, sizeof(origin));
    if (err == ESP_ERR_NOT_FOUND) return true; // Local HTTP clients can omit Origin.
    return err == ESP_OK && strncmp(origin, "http://", 7) == 0 &&
           (strcmp(origin + 7, address) == 0 || strcmp(origin + 7, with_port) == 0);
}

access_t local_http_authorize(httpd_req_t *req, bool hotspot_required)
{
    char address[16], host[20], host_with_port[20], local[4];
    access_t access = access_interface(httpd_req_to_sockfd(req), address);
    if (access != ACCESS_DENIED) snprintf(host_with_port, sizeof(host_with_port), "%s:80", address);
    if (access == ACCESS_DENIED || (hotspot_required && access != ACCESS_HOTSPOT) ||
            httpd_req_get_hdr_value_str(req, "Host", host, sizeof(host)) != ESP_OK ||
            (strcmp(host, address) != 0 && strcmp(host, host_with_port) != 0) ||
            (req->method == HTTP_POST &&
             (httpd_req_get_hdr_value_str(req, "X-QCBY-Local", local, sizeof(local)) != ESP_OK ||
              strcmp(local, "1") != 0 || !local_origin(req, address, host_with_port)))) {
        httpd_resp_set_hdr(req, "Connection", "close");
        httpd_resp_send_err(req, HTTPD_403_FORBIDDEN, "Access this setting from the board hotspot");
        return ACCESS_DENIED;
    }
    if (access == ACCESS_LAN && !check_basic_auth(req)) {
        httpd_resp_set_hdr(req, "Connection", "close");
        httpd_resp_set_status(req, "401 Unauthorized");
        httpd_resp_set_hdr(req, "WWW-Authenticate", "Basic realm=\"QCBY LAN\", charset=\"UTF-8\"");
        httpd_resp_set_hdr(req, "Cache-Control", "no-store");
        httpd_resp_sendstr(req, "Sign in to QCBY LAN");
        return ACCESS_DENIED;
    }
    return access;
}

void local_http_headers(httpd_req_t *req)
{
    httpd_resp_set_hdr(req, "Cache-Control", "no-store");
    httpd_resp_set_hdr(req, "X-Content-Type-Options", "nosniff");
    httpd_resp_set_hdr(req, "Referrer-Policy", "no-referrer");
    httpd_resp_set_hdr(req, "Content-Security-Policy",
        "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
        "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
}

esp_err_t local_http_json(httpd_req_t *req, cJSON *root)
{
    char *body = root ? cJSON_PrintUnformatted(root) : NULL;
    cJSON_Delete(root);
    if (!body) return httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, NULL);
    local_http_headers(req);
    httpd_resp_set_type(req, "application/json; charset=utf-8");
    esp_err_t err = httpd_resp_sendstr(req, body);
    cJSON_free(body);
    return err;
}

esp_err_t local_http_recv_body(httpd_req_t *req, char *buffer, size_t max_size, size_t *out_len)
{
    if (req->content_len >= max_size) {
        return ESP_ERR_INVALID_SIZE;
    }
    size_t read = 0;
    while (read < req->content_len) {
        int count = httpd_req_recv(req, buffer + read, req->content_len - read);
        if (count <= 0) return ESP_FAIL;
        read += count;
    }
    buffer[read] = '\0';
    *out_len = read;
    return ESP_OK;
}


esp_err_t local_http_error(httpd_req_t *req, const char *status, const char *message, bool close)
{
    if (close) httpd_resp_set_hdr(req, "Connection", "close");
    httpd_resp_set_status(req, status);
    cJSON *body = cJSON_CreateObject();
    if (body) {
        cJSON_AddBoolToObject(body, "ok", false);
        cJSON_AddStringToObject(body, "error", message);
    }
    esp_err_t err = local_http_json(req, body);
    return close ? ESP_FAIL : err;
}

esp_err_t local_http_reject(httpd_req_t *req, httpd_err_code_t code, const char *message)
{
    httpd_resp_send_err(req, code, message);
    return ESP_FAIL;
}

void local_http_init(void)
{
    char credentials[sizeof("admin:") + LAN_ACCESS_CODE_LENGTH];
    snprintf(credentials, sizeof(credentials), "admin:%s", local_wifi_lan_code());
    strlcpy(lan_auth, "Basic ", sizeof(lan_auth));
    size_t encoded;
    ESP_ERROR_CHECK(mbedtls_base64_encode((unsigned char *)lan_auth + 6, sizeof(lan_auth) - 6,
                    &encoded, (const unsigned char *)credentials, strlen(credentials)) == 0 ? ESP_OK : ESP_FAIL);
    memset(credentials, 0, sizeof(credentials));
}
#endif

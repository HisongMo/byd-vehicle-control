#pragma once

#include "esp_err.h"
#include "esp_netif_ip_addr.h"
#include "esp_wifi_types.h"

void usb_provision_init(void);
void usb_provision_start(void);
void usb_provision_lan_ready(esp_ip4_addr_t ip, const char *ssid);
void usb_provision_wifi_fail(const char *reason);
// Transfers ownership of the scan records to the shared USB/UART0 console.
void usb_provision_scan_done(esp_err_t error, wifi_ap_record_t *records, uint16_t count);

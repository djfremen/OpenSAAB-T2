// SPDX-License-Identifier: MPL-2.0
#include <stdint.h>
#include <stddef.h>
typedef struct OfflineSession OfflineSession;
int32_t opensaab_validate_component(const char *, const char *, char *, size_t);
OfflineSession *opensaab_create_offline(const char *, const char *, char *, size_t);
int32_t opensaab_advance(OfflineSession *, uint32_t);
int32_t opensaab_key(OfflineSession *, uint8_t);
int32_t opensaab_copy_rgba(OfflineSession *, uint8_t *, size_t);
char *opensaab_snapshot(const OfflineSession *);
void opensaab_free_string(char *);
void opensaab_destroy(OfflineSession *);

char *opensaab_product_json(const char *input);
int32_t opensaab_observe(const OfflineSession *session);

int32_t opensaab_finish(OfflineSession *, char *, size_t);

char *opensaab_interface_contract(void);

typedef struct VlinkerSession VlinkerSession;
VlinkerSession *opensaab_vlinker_create(int32_t read_vin);
char *opensaab_vlinker_event(VlinkerSession *, const char *input);
void opensaab_vlinker_destroy(VlinkerSession *);
void opensaab_vlinker_free_string(char *);
int32_t opensaab_vlinker_allowed(const char *command);
VlinkerSession *opensaab_vlinker_create_startup(void);

typedef struct ConnectionSession ConnectionSession;
ConnectionSession *opensaab_connection_create(const char *root);
char *opensaab_connection_event(ConnectionSession *, const char *input);
void opensaab_connection_destroy(ConnectionSession *);

VlinkerSession *opensaab_vlinker_create_probe(int32_t codes);

int32_t opensaab_vlinker_busy(void);
char *opensaab_hscan_report_json(const char *input);

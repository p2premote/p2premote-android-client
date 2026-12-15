#ifndef P2PREMOTE_MOBILE_H
#define P2PREMOTE_MOBILE_H
#include <stdint.h>
char *p2p_mobile_start(const char *request);
char *p2p_mobile_wait_approval(void);
void p2p_mobile_stop(void);
char *p2p_mobile_speed(const char *request);
void p2p_mobile_free(char *value);
#endif

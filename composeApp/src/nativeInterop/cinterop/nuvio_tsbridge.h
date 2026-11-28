#ifndef NUVIO_TSBRIDGE_H
#define NUVIO_TSBRIDGE_H

#ifdef __cplusplus
extern "C" {
#endif

char* nuvio_tsbridge_start(const char* state_dir);
void nuvio_tsbridge_stop(void);
void nuvio_tsbridge_free_string(char* str);

#ifdef __cplusplus
}
#endif

#endif

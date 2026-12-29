#pragma once
// zap_c_api.h — Minimal C ABI boundary for Swift/ObjC++ (iOS) & JNI (Android)
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct zap_ctx zap_ctx_t;

zap_ctx_t* zap_open(const char* data_dir);
void       zap_close(zap_ctx_t* ctx);

// All query helpers return heap-allocated UTF-8 JSON; release with zap_free().
char* zap_health_json(zap_ctx_t* ctx, int has_pmtiles);
char* zap_route_json(zap_ctx_t* ctx, double from_lat, double from_lon,
                     double to_lat, double to_lon, const char* query_params);
char* zap_pois_json(zap_ctx_t* ctx, double min_lat, double max_lat,
                    double min_lon, double max_lon, uint32_t cat_mask, int limit);
char* zap_masts_json(zap_ctx_t* ctx, double min_lat, double max_lat,
                     double min_lon, double max_lon, int limit);
char* zap_los_json(zap_ctx_t* ctx, double lat1, double lon1, double h1_m,
                   double lat2, double lon2, double h2_m, double freq_mhz);
void  zap_free(char* ptr);

#ifdef __cplusplus
}
#endif

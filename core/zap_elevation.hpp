#pragma once
// zap_elevation.hpp — Zero-dependency POSIX-mmap DACH DEM elevation sampler (C++20)
// Works identically on Linux x86_64 (PC) and Android arm64-v8a (NDK).
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sstream>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>
#include <vector>
#include <unistd.h>

namespace zap {

struct ZapDemHeader {
    char     magic[8];
    double   lat_min;
    double   lat_max;
    double   lon_min;
    double   lon_max;
    uint32_t rows;
    uint32_t cols;
    uint32_t step_arcsec;
    uint8_t  reserved[12];
};
static_assert(sizeof(ZapDemHeader) == 64, "ZapDemHeader must be 64 bytes");

class ZapElevation {
public:
    ZapElevation() = default;
    ~ZapElevation() { close(); }

    ZapElevation(const ZapElevation&) = delete;
    ZapElevation& operator=(const ZapElevation&) = delete;

    bool open(const std::string& path) {
        close();
        fd_ = ::open(path.c_str(), O_RDONLY);
        if (fd_ < 0) return false;
        struct stat st{};
        if (::fstat(fd_, &st) != 0 || size_t(st.st_size) < sizeof(ZapDemHeader)) {
            close();
            return false;
        }
        size_ = size_t(st.st_size);
        void* p = ::mmap(nullptr, size_, PROT_READ, MAP_SHARED, fd_, 0);
        if (p == MAP_FAILED) {
            close();
            return false;
        }
        base_ = static_cast<const uint8_t*>(p);
        std::memcpy(&hdr_, base_, sizeof(ZapDemHeader));
        if (std::memcmp(hdr_.magic, "ZAPDEM01", 8) != 0 || hdr_.rows < 2 || hdr_.cols < 2) {
            close();
            return false;
        }
        size_t need = sizeof(ZapDemHeader) + size_t(hdr_.rows) * size_t(hdr_.cols) * sizeof(int16_t);
        if (size_ < need) {
            close();
            return false;
        }
        data_ = reinterpret_cast<const int16_t*>(base_ + sizeof(ZapDemHeader));
        return true;
    }

    void close() {
        if (base_) { ::munmap(const_cast<uint8_t*>(base_), size_); base_ = nullptr; }
        if (fd_ >= 0) { ::close(fd_); fd_ = -1; }
        data_ = nullptr;
        size_ = 0;
    }

    bool is_open() const { return data_ != nullptr; }

    // Bilinear interpolated elevation in meters; returns NaN if outside coverage or closed.
    double sample(double lat, double lon) const {
        if (!data_) return std::nan("");
        if (lat < hdr_.lat_min || lat > hdr_.lat_max || lon < hdr_.lon_min || lon > hdr_.lon_max) {
            return std::nan("");
        }
        double r_f = (lat - hdr_.lat_min) / (hdr_.lat_max - hdr_.lat_min) * double(hdr_.rows - 1);
        double c_f = (lon - hdr_.lon_min) / (hdr_.lon_max - hdr_.lon_min) * double(hdr_.cols - 1);
        uint32_t r0 = std::min(uint32_t(r_f), hdr_.rows - 2);
        uint32_t c0 = std::min(uint32_t(c_f), hdr_.cols - 2);
        double dr = r_f - double(r0);
        double dc = c_f - double(c0);

        size_t idx00 = size_t(r0) * hdr_.cols + c0;
        double z00 = double(data_[idx00]);
        double z01 = double(data_[idx00 + 1]);
        double z10 = double(data_[idx00 + hdr_.cols]);
        double z11 = double(data_[idx00 + hdr_.cols + 1]);
        double z0 = z00 + (z01 - z00) * dc;
        double z1 = z10 + (z11 - z10) * dc;
        return z0 + (z1 - z0) * dr;
    }
    // Appends ,"elev":{"pts":[[along_m,elev_m],...],"ascent_m":..,"descent_m":..,"min_m":..,"max_m":..}
    void append_route_json(std::ostringstream& os, const std::vector<std::pair<double, double>>& coords_lonlat) const {
        if (!is_open() || coords_lonlat.size() < 2) return;
        const size_t N = coords_lonlat.size();
        constexpr double D2R = 3.14159265358979323846 / 180.0;
        auto hav = [](double la1, double lo1, double la2, double lo2) {
            double dlat = (la2 - la1) * D2R, dlon = (lo2 - lo1) * D2R;
            double a = std::sin(dlat * 0.5) * std::sin(dlat * 0.5) +
                       std::cos(la1 * D2R) * std::cos(la2 * D2R) *
                       std::sin(dlon * 0.5) * std::sin(dlon * 0.5);
            return 12742000.0 * std::asin(std::min(1.0, std::sqrt(a)));
        };
        std::vector<std::pair<double, double>> raw;
        raw.reserve(256);
        double along = 0.0, last_s = -1e9;
        for (size_t i = 0; i < N; ++i) {
            if (i > 0) along += hav(coords_lonlat[i - 1].second, coords_lonlat[i - 1].first,
                                    coords_lonlat[i].second, coords_lonlat[i].first);
            if (i == 0 || i + 1 == N || along - last_s >= 60.0) {
                double z = sample(coords_lonlat[i].second, coords_lonlat[i].first);
                if (!std::isnan(z)) {
                    raw.emplace_back(along, z);
                    last_s = along;
                }
            }
        }
        if (raw.size() < 2) return;
        double asc = 0.0, desc = 0.0, ref_z = raw.front().second;
        double min_z = ref_z, max_z = ref_z;
        for (const auto& p : raw) {
            if (p.second < min_z) min_z = p.second;
            if (p.second > max_z) max_z = p.second;
            double dz = p.second - ref_z;
            if (dz >= 4.0) { asc += dz; ref_z = p.second; }
            else if (dz <= -4.0) { desc += -dz; ref_z = p.second; }
        }
        // Downsample output points to <= 160 for fast JSON/Canvas
        size_t stride = std::max<size_t>(1, raw.size() / 160);
        char jb[96];
        std::snprintf(jb, sizeof(jb),
            ",\"elev\":{\"ascent_m\":%.0f,\"descent_m\":%.0f,\"min_m\":%.0f,\"max_m\":%.0f,\"pts\":[",
            asc, desc, min_z, max_z);
        os << jb;
        bool first = true;
        for (size_t i = 0; i < raw.size(); i += stride) {
            if (!first) os << ',';
            std::snprintf(jb, sizeof(jb), "[%.0f,%.1f]", raw[i].first, raw[i].second);
            os << jb;
            first = false;
        }
        if ((raw.size() - 1) % stride != 0) {
            std::snprintf(jb, sizeof(jb), ",[%.0f,%.1f]", raw.back().first, raw.back().second);
            os << jb;
        }
        os << "]}";
    }

    // Local topographic prominence in meters relative to ~600m ring average
    double prominence(double lat, double lon) const {
        double zc = sample(lat, lon);
        if (std::isnan(zc)) return 0.0;
        constexpr double dlat = 600.0 / 111320.0;
        double dlon = dlat / std::max(0.2, std::cos(lat * 3.14159265358979323846 / 180.0));
        double sum = 0.0; int cnt = 0;
        const double offs[4][2] = {{dlat, 0}, {-dlat, 0}, {0, dlon}, {0, -dlon}};
        for (auto& o : offs) {
            double z = sample(lat + o[0], lon + o[1]);
            if (!std::isnan(z)) { sum += z; cnt++; }
        }
        return cnt ? (zc - sum / cnt) : 0.0;
    }

    // 868 MHz LoRa Relay Line-of-Sight & 1st Fresnel Zone profile between (lat1,lon1,h1) and (lat2,lon2,h2)
    std::string los_json(double lat1, double lon1, double h1_m,
                         double lat2, double lon2, double h2_m,
                         double freq_mhz = 868.0, int samples = 96) const {
        if (!is_open()) return "{\"ok\":false,\"error\":\"DEM not loaded\"}";
        double z1 = sample(lat1, lon1), z2 = sample(lat2, lon2);
        if (std::isnan(z1) || std::isnan(z2)) return "{\"ok\":false,\"error\":\"Outside DEM coverage\"}";
        constexpr double PI = 3.14159265358979323846;
        auto rad = [](double d) { return d * PI / 180.0; };
        double dlat = rad(lat2 - lat1), dlon = rad(lon2 - lon1);
        double sa = std::sin(dlat * 0.5), sb = std::sin(dlon * 0.5);
        double ah = sa * sa + std::cos(rad(lat1)) * std::cos(rad(lat2)) * sb * sb;
        double dist_m = 2.0 * 6371000.0 * std::asin(std::min(1.0, std::sqrt(ah)));
        if (dist_m < 10.0) return "{\"ok\":false,\"error\":\"Points too close\"}";

        double f_mhz = std::clamp(freq_mhz, 100.0, 6000.0);
        double lambda_m = 299.792458 / f_mhz;
        constexpr double RE_EFF = 6371000.0 * (4.0 / 3.0); // 4/3 effective Earth radius (~8495 km)
        int N = std::clamp(samples, 24, 160);
        double a_top = z1 + std::max(0.0, h1_m);
        double b_top = z2 + std::max(0.0, h2_m);

        double min_clear_m = 1e9, min_f60_m = 1e9, max_f1_m = 0.0;
        double worst_d_m = 0.0;
        std::ostringstream os;
        os.setf(std::ios::fixed);
        os.precision(1);
        os << "{\"ok\":true,\"dist_m\":" << dist_m
           << ",\"freq_mhz\":" << f_mhz
           << ",\"z1_m\":" << z1 << ",\"z2_m\":" << z2
           << ",\"h1_m\":" << h1_m << ",\"h2_m\":" << h2_m
           << ",\"pts\":[";
        for (int i = 0; i <= N; ++i) {
            double t = double(i) / double(N);
            double la = lat1 + (lat2 - lat1) * t;
            double lo = lon1 + (lon2 - lon1) * t;
            double d  = dist_m * t;
            double zt = sample(la, lo);
            if (std::isnan(zt)) zt = z1 + (z2 - z1) * t;
            double bulge = (d * (dist_m - d)) / (2.0 * RE_EFF);
            double eff_terr = zt + bulge;
            double los_z = a_top + (b_top - a_top) * t;
            double f1 = std::sqrt(std::max(0.0, lambda_m * d * (dist_m - d) / dist_m));
            if (f1 > max_f1_m) max_f1_m = f1;
            if (i > 0 && i < N) {
                double clr = los_z - eff_terr;
                double f60 = clr - 0.6 * f1;
                if (clr < min_clear_m) { min_clear_m = clr; worst_d_m = d; }
                if (f60 < min_f60_m) min_f60_m = f60;
            }
            if (i > 0) os << ',';
            os << '[' << d << ',' << eff_terr << ',' << los_z << ',' << f1 << ']';
        }
        double fspl_db = 32.44 + 20.0 * std::log10(dist_m / 1000.0) + 20.0 * std::log10(f_mhz);
        const char* status = (min_clear_m < 0.0) ? "blocked" : (min_f60_m < 0.0 ? "fresnel" : "clear");
        os << "],\"min_clear_m\":" << min_clear_m
           << ",\"min_fresnel60_m\":" << min_f60_m
           << ",\"max_f1_m\":" << max_f1_m
           << ",\"worst_d_m\":" << worst_d_m
           << ",\"fspl_db\":" << fspl_db
           << ",\"status\":\"" << status << "\"}";
        return os.str();
    }

private:
    int fd_ = -1;
    const uint8_t* base_ = nullptr;
    size_t size_ = 0;
    ZapDemHeader hdr_{};
    const int16_t* data_ = nullptr;
};

} // namespace zap

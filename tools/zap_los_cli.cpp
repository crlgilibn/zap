// zap_los_cli.cpp — Standalone 868 MHz LoRa Relay Line-of-Sight & 1st Fresnel Zone CLI
// Build: g++ -std=c++20 -O3 -Icore tools/zap_los_cli.cpp -lm -o zap_los_cli
#include "zap_elevation.hpp"
#include <cstdlib>
#include <iostream>

int main(int argc, char** argv) {
    if (argc < 8) {
        std::cerr << "Usage: " << argv[0]
                  << " <dem.bin> <lat1> <lon1> <h1_m> <lat2> <lon2> <h2_m> [freq_mhz=868]\n";
        return 2;
    }
    zap::ZapElevation dem;
    if (!dem.open(argv[1])) {
        std::cerr << "Failed to open DEM file: " << argv[1] << "\n";
        return 1;
    }
    double lat1 = std::atof(argv[2]), lon1 = std::atof(argv[3]), h1 = std::atof(argv[4]);
    double lat2 = std::atof(argv[5]), lon2 = std::atof(argv[6]), h2 = std::atof(argv[7]);
    double freq = (argc >= 9) ? std::atof(argv[8]) : 868.0;
    std::cout << dem.los_json(lat1, lon1, h1, lat2, lon2, h2, freq) << "\n";
    return 0;
}

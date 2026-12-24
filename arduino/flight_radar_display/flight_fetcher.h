#pragma once

#include <Arduino.h>

struct Flight {
  char callsign[12];       // flight callsign (e.g. EJU35XM)
  char icao24[8];          // hex transponder code (e.g. 3c4b26)
  char origin[6];          // departure_iata
  char destination[6];     // arrival_iata
  char aircraft[20];       // aircraft_name_short or type ICAO
  char operator_name[28];
  char origin_name[28];    // departure_name (truncated)
  char dest_name[28];      // arrival_name   (truncated)
  char image_url[320];     // proxied image URL (backend resize proxy)
  bool image_exact;        // true when type == "EXACT" (real photo)
  float altitude;          // feet  (converted from metres)
  float speed;             // km/h  (converted from m/s x3.6)
  float heading;
  float lat;
  float lon;
  float distance_km;
  float vertical_rate;     // m/s, positive = climbing
  float bearing;           // degrees from observer (0 = N, clockwise)
  float elevation;         // degrees above the horizon; < 0 when backend doesn't send it
};

// Full scale of the mini radar, updated from the backend response.
extern float radarRangeKm;

// Wraps a remote image URL with the backend resize proxy so that it decodes at scale=1.

void buildProxiedImageUrl(char *dst, size_t dstLen, const char *origUrl, int w, int h);

// Returns the number of flights, or -1 when live data is unavailable (which is NOT an empty sky).
int fetchFlights(Flight *out, int maxCount);

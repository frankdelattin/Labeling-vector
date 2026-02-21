package com.labelingvector.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.labelingvector.model.Cluster;
import com.labelingvector.model.Photo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reverse geocoding service using OpenStreetMap Nominatim API.
 * Caches results to avoid repeated lookups for nearby coordinates.
 */
public class ReverseGeocodingService {

    private static final Logger logger = LoggerFactory.getLogger(ReverseGeocodingService.class);

    private static final String NOMINATIM_URL = "https://nominatim.openstreetmap.org/reverse?format=json&lat=%f&lon=%f&zoom=10&addressdetails=1&accept-language=en";
    private static final int TIMEOUT_MS = 5_000;

    // Cache: rounded coordinates (2 decimal places) → city name
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    // Sentinel value for cached "no city found" results
    private static final String NO_CITY = "__NONE__";

    /**
     * Get the city name for a cluster based on the first photo with GPS data.
     * Only returns city/town level names (no villages or hamlets).
     */
    public String getCityForCluster(Cluster cluster) {
        for (Photo photo : cluster.getPhotos()) {
            if (photo.hasGps()) {
                String city = reverseGeocode(photo.getLatitude(), photo.getLongitude());
                return (city != null && !city.isBlank()) ? city : null;
            }
        }
        return null;
    }

    /**
     * Reverse geocode a lat/lon pair to a city name.
     * Uses a cache keyed on coordinates rounded to 2 decimal places (~1km precision).
     */
    private String reverseGeocode(double lat, double lon) {
        // Round to 2 decimal places for caching (~1km grid)
        String cacheKey = String.format(Locale.US, "%.2f,%.2f", lat, lon);
        if (cache.containsKey(cacheKey)) {
            String cached = cache.get(cacheKey);
            return NO_CITY.equals(cached) ? null : cached;
        }

        try {
            String urlStr = String.format(Locale.US, NOMINATIM_URL, lat, lon);
            HttpURLConnection conn = (HttpURLConnection) URI.create(urlStr).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "LabelingVector/2.0");
            conn.setRequestProperty("Accept-Language", "en");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);

            int status = conn.getResponseCode();
            if (status != 200) {
                logger.warn("Nominatim returned status {} for ({}, {})", status, lat, lon);
                return null;
            }

            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
            }

            JsonObject json = JsonParser.parseString(sb.toString()).getAsJsonObject();
            String city = extractCityName(json);
            cache.put(cacheKey, city != null ? city : NO_CITY);
            logger.info("Reverse geocoded ({}, {}) → '{}'", lat, lon, city);

            // Respect Nominatim rate limit (1 req/sec)
            Thread.sleep(1100);
            return city;

        } catch (Exception e) {
            logger.warn("Reverse geocoding failed for ({}, {}): {}", lat, lon, e.getMessage());
            return null;
        }
    }

    /**
     * Extract the best city-level name from Nominatim's address response.
     * Tries: city → town → village → municipality → county (in order of preference).
     */
    private String extractCityName(JsonObject json) {
        if (!json.has("address")) return null;
        JsonObject addr = json.getAsJsonObject("address");

        // Only accept city or town level (skip village, municipality, county)
        for (String field : new String[]{"city", "town"}) {
            if (addr.has(field)) {
                return addr.get(field).getAsString();
            }
        }
        return null;
    }
}

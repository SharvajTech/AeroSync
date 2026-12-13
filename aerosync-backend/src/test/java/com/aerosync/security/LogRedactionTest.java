package com.aerosync.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class LogRedactionTest {

    @Test
    void removesCredentialsFromUrlsAndHeaders() {
        assertEquals("GET https://api.example.com/weather?q=Mumbai&appid=***&units=metric failed",
                LogRedaction.redact("GET https://api.example.com/weather?q=Mumbai&appid=abc123&units=metric failed"));
        assertEquals("POST /v1beta/models/x:generateContent?key=*** 403",
                LogRedaction.redact("POST /v1beta/models/x:generateContent?key=AIzaSecret 403"));
        assertEquals("Authorization: Bearer ***", LogRedaction.redact("Authorization: Bearer eyJhbGciOi.x.y"));
        assertEquals("plain message", LogRedaction.redact("plain message"));
        assertNull(LogRedaction.redact(null));
    }

    @Test
    void removesTheAviationstackAccessKeyAndClientSecrets() {
        assertEquals("GET https://api.aviationstack.com/v1/flights?access_key=***&flight_iata=AI101",
                LogRedaction.redact("GET https://api.aviationstack.com/v1/flights?access_key=0123abcd&flight_iata=AI101"));
        assertEquals("grant_type=client_credentials&client_id=x&client_secret=***",
                LogRedaction.redact("grant_type=client_credentials&client_id=x&client_secret=s3cr3t"));
    }
}

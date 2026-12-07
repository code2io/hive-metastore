package com.peaka.hms.s3;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretStoreBucketSettingsTest
{
    private HttpServer server;
    private final Map<String, String> answers = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile int failWith;
    private final MutableClock clock = new MutableClock();

    @BeforeEach
    void start()
            throws IOException
    {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/secret/", exchange -> {
            requests.incrementAndGet();
            String query = exchange.getRequestURI().getQuery();
            String body = failWith != 0 ? null : answers.get(exchange.getRequestURI().getPath() + "?" + query);
            int status = failWith != 0 ? failWith : body == null ? 404 : 200;
            byte[] bytes = body == null ? new byte[0] : body.getBytes(UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop()
    {
        server.stop(0);
    }

    private SecretStoreBucketSettings store()
    {
        return new SecretStoreBucketSettings(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "hms-s3",
                Duration.ofMinutes(5),
                Duration.ofSeconds(30),
                Duration.ofHours(1),
                Duration.ofSeconds(5),
                clock);
    }

    private void register(String bucket, String json)
    {
        answers.put("/secret/hms-s3?path=/buckets/" + bucket, json);
    }

    @Test
    void readsTheBucketsSettings()
            throws IOException
    {
        register("customer-a", """
                {"accessKey": "AK", "secretKey": "SK", "endpoint": "https://minio.example:9000", "region": "eu-west-1", "pathStyleAccess": true}""");

        BucketSettings settings = store().get("customer-a").orElseThrow();

        assertEquals("AK", settings.accessKey());
        assertEquals("SK", settings.secretKey());
        assertEquals("https://minio.example:9000", settings.endpoint());
        assertEquals("eu-west-1", settings.region());
        assertTrue(settings.pathStyleAccess());
        assertFalse(settings.toString().contains("SK"), settings.toString());
        assertFalse(settings.toString().contains("AK"), settings.toString());
    }

    @Test
    void followsAPointerToTheConnectionCredential()
            throws IOException
    {
        register("customer-b", """
                {"projectId": "Prj1", "connectionId": "c-1"}""");
        answers.put("/secret/secret.apps.Prj1?path=/connections/c-1", """
                {"type": "EXTERNAL_STORAGE", "credentialSchemaType": "external_storage_credential_schema",
                 "credential": {"accessKey": "AK2", "secretKey": "SK2", "region": "us-east-2", "bucket": "customer-b", "folder": "peaka"}}""");

        BucketSettings settings = store().get("customer-b").orElseThrow();

        assertEquals("AK2", settings.accessKey());
        assertEquals("SK2", settings.secretKey());
        assertEquals("us-east-2", settings.region());
        assertTrue(settings.pathStyleAccess());
    }

    @Test
    void aPointerKeepsAnExplicitPathStyle()
            throws IOException
    {
        register("customer-b", """
                {"projectId": "Prj1", "connectionId": "c-1"}""");
        answers.put("/secret/secret.apps.Prj1?path=/connections/c-1", """
                {"credential": {"accessKey": "AK2", "secretKey": "SK2", "pathStyleAccess": false}}""");

        assertFalse(store().get("customer-b").orElseThrow().pathStyleAccess());
    }

    @Test
    void aPointerToAMissingConnectionIsAnError()
    {
        register("customer-b", """
                {"projectId": "Prj1", "connectionId": "gone"}""");

        assertThrows(IOException.class, () -> store().get("customer-b"));
    }

    @Test
    void aHalfPointerIsAnError()
    {
        register("customer-b", """
                {"connectionId": "c-1"}""");

        assertThrows(IOException.class, () -> store().get("customer-b"));
    }

    @Test
    void anUnknownBucketIsEmptyNotAnError()
            throws IOException
    {
        assertEquals(Optional.empty(), store().get("nobody"));
    }

    @Test
    void aBucketWithoutKeysIsAnError()
    {
        register("broken", """
                {"endpoint": "https://s3.us-east-2.amazonaws.com"}""");

        assertThrows(IOException.class, () -> store().get("broken"));
    }

    @Test
    void answersAreKeptForTheTtlAndReadAgainAfter()
            throws IOException
    {
        register("customer-a", """
                {"accessKey": "OLD", "secretKey": "SK"}""");
        SecretStoreBucketSettings store = store();
        assertEquals("OLD", store.get("customer-a").orElseThrow().accessKey());

        register("customer-a", """
                {"accessKey": "NEW", "secretKey": "SK"}""");
        clock.advance(Duration.ofMinutes(4));
        assertEquals("OLD", store.get("customer-a").orElseThrow().accessKey());
        assertEquals(1, requests.get());

        clock.advance(Duration.ofMinutes(2));
        assertEquals("NEW", store.get("customer-a").orElseThrow().accessKey());
        assertEquals(2, requests.get());
    }

    @Test
    void aShortOutageServesTheLastAnswerALongOneFails()
            throws IOException
    {
        register("customer-a", """
                {"accessKey": "AK", "secretKey": "SK"}""");
        SecretStoreBucketSettings store = store();
        store.get("customer-a");

        failWith = 503;
        clock.advance(Duration.ofMinutes(10));
        assertEquals("AK", store.get("customer-a").orElseThrow().accessKey());

        clock.advance(Duration.ofHours(1));
        assertThrows(IOException.class, () -> store.get("customer-a"));
    }

    @Test
    void anOutageIsNeverReadAsNotRegistered()
    {
        failWith = 500;
        assertThrows(IOException.class, () -> store().get("customer-a"));
    }

    @Test
    void anUnknownBucketIsAskedAgainSoon()
            throws IOException
    {
        SecretStoreBucketSettings store = store();
        assertEquals(Optional.empty(), store.get("late"));

        register("late", """
                {"accessKey": "AK", "secretKey": "SK"}""");
        assertEquals(Optional.empty(), store.get("late"));
        clock.advance(Duration.ofSeconds(31));
        assertTrue(store.get("late").isPresent());
    }

    static final class MutableClock
            extends Clock
    {
        private Instant now = Instant.parse("2026-12-08T00:00:00Z");

        void advance(Duration duration)
        {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone)
        {
            return this;
        }

        @Override
        public Instant instant()
        {
            return now;
        }
    }
}

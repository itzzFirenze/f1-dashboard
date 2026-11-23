package com.f1dashboard.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.concurrent.atomic.AtomicInteger;

@Service
@Slf4j
public class KeepAliveService {

   @Value("${app.self-ping-url:}")
   private String selfPingUrl;

   /**
    * Dedicated RestTemplate with explicit timeouts so a cold-start ping never
    * hangs the Spring scheduler thread pool.
    * SimpleClientHttpRequestFactory is used because RestTemplateBuilder no longer
    * exposes connectTimeout/readTimeout in Spring Boot 3.x.
    */
   private final RestTemplate pingClient;

   private final AtomicInteger consecutiveFailures = new AtomicInteger(0);

   public KeepAliveService() {
      SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
      factory.setConnectTimeout(10_000); // 10 seconds
      factory.setReadTimeout(15_000);    // 15 seconds
      this.pingClient = new RestTemplate(factory);
   }

   @EventListener(ApplicationReadyEvent.class)
   public void onStartup() {
      if (selfPingUrl == null || selfPingUrl.isBlank()) {
         log.info("[KeepAlive] Self-ping disabled (APP_SELF_PING_URL not set). " +
               "Set APP_SELF_PING_URL to this service's public URL to prevent Render spin-down.");
      } else {
         log.info("[KeepAlive] Self-ping enabled - pinging {} every 8 minutes.", selfPingUrl);
         ping();
      }
   }

   /**
    * Fires every 8 minutes (480 000 ms) using fixedDelay so the next ping is always
    * scheduled AFTER the previous one completes - prevents pile-up under slow cold starts.
    */
   @Scheduled(fixedDelayString = "${app.self-ping-interval-ms:480000}")
   public void scheduledPing() {
      if (selfPingUrl != null && !selfPingUrl.isBlank()) {
         ping();
      }
   }

   private void ping() {
      String url = selfPingUrl.endsWith("/")
            ? selfPingUrl + "api/health"
            : selfPingUrl + "/api/health";
      try {
         pingClient.getForObject(url, String.class);
         int prev = consecutiveFailures.getAndSet(0);
         if (prev > 0) {
            log.info("[KeepAlive] Ping recovered after {} failure(s) - {}", prev, url);
         } else {
            log.debug("[KeepAlive] Ping OK - {}", url);
         }
      } catch (Exception e) {
         int failures = consecutiveFailures.incrementAndGet();
         log.warn("[KeepAlive] Ping failed ({} consecutive): {} - {}", failures, url, e.getMessage());
      }
   }
}

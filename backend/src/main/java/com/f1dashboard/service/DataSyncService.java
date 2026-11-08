package com.f1dashboard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.f1dashboard.config.CacheConfig;
import com.f1dashboard.entity.*;
import com.f1dashboard.enums.RaceStatus;
import com.f1dashboard.repository.*;
import com.f1dashboard.util.CircuitDataSeeder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class DataSyncService {

   @Value("${app.api.jolpica-base-url:https://api.jolpi.ca/ergast/f1}")
   private String jolpicaBaseUrl;

   @Value("${app.api.jolpica-alpha-url:https://api.jolpi.ca/f1/alpha}")
   private String jolpicaAlphaBaseUrl;

   private final RestTemplate restTemplate;
   private final DriverRepository driverRepository;
   private final ConstructorRepository constructorRepository;
   private final RaceRepository raceRepository;
   private final RaceResultRepository raceResultRepository;
   private final CircuitRepository circuitRepository;
   private final RaceSessionRepository raceSessionRepository;
   private final CircuitSyncHelper circuitSyncHelper;
   private final CacheManager cacheManager;
   private final CacheWarmupService cacheWarmupService;
   private final com.f1dashboard.config.SeasonConfig seasonConfig;

   private final ObjectMapper objectMapper = new ObjectMapper();

   @Scheduled(cron = "${app.api.sync-cron:0 0 */6 * * *}")
   public void syncData() {
      log.info("Starting scheduled dynamic data synchronization...");
      try {
         syncRaceCalendar(); // First build the calendar
         syncConstructorStandings(); // Then sync constructors
         syncDriverStandings(); // Then sync drivers
         syncRaceResults(); // Finally populate results
         syncSprintResults();
         syncQualifyingResults();
         syncSprintQualifyingResults();
         updateRaceStatusesByDate(); // Reconcile statuses based on today's date
         clearReadCaches();
         cacheWarmupService.warmCommonCaches();
         log.info("Data synchronization completed successfully.");
      } catch (Exception e) {
         log.warn("Data sync failed. Error: {}", e.getMessage(), e);
         clearReadCaches();
      }
   }

   /**
    * Runs every 5 minutes.
    * Detects result-producing sessions (Race, Qualifying, Sprint, Sprint Qualifying)
    * that have already started but whose results are not yet in the database.
    * Triggers a targeted sync for each such session and keeps retrying until results land.
    * The window for retrying is 4 hours after session start for race, 3 hours for the rest.
    */
   @Scheduled(cron = "0 */5 * * * *")
   @Transactional
   public void syncPostSessionResults() {
      LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
      LocalDate today = nowUtc.toLocalDate();
      // Look across up to 4 days ago to 3 days ahead to cover the entire race weekend across all timezones
      LocalDate fromDate = today.minusDays(4);
      LocalDate toDate = today.plusDays(3);

      int currentSeason = today.getYear();
      List<Race> recentRaces = raceRepository.findBySeasonAndRaceDateBetween(currentSeason, fromDate, toDate);
      if (recentRaces.isEmpty()) return;

      boolean anySynced = false;

      for (Race race : recentRaces) {
         List<com.f1dashboard.entity.RaceSession> sessions =
               raceSessionRepository.findByRaceIdOrderBySessionDateAscSessionTimeAsc(race.getId());

         for (com.f1dashboard.entity.RaceSession session : sessions) {
            if (session.getSessionDate() == null || session.getSessionTime() == null) continue;

            com.f1dashboard.enums.SessionType type = session.getSessionType();

            // Only check sessions that produce RaceResult records
            if (type == com.f1dashboard.enums.SessionType.FP1
                  || type == com.f1dashboard.enums.SessionType.FP2
                  || type == com.f1dashboard.enums.SessionType.FP3) continue;

            LocalDateTime sessionStart = LocalDateTime.of(session.getSessionDate(), session.getSessionTime());

            // Session hasn't started yet — nothing to do
            if (sessionStart.isAfter(nowUtc)) continue;

            long minutesSinceStart = Duration.between(sessionStart, nowUtc).toMinutes();

            // Session is still actively running on track — results cannot possibly exist yet
            if (minutesSinceStart < getMinSessionDurationMinutes(type)) continue;

            // Outside the retry window — give up on this session
            if (minutesSinceStart > getPostSyncWindowMinutes(type)) continue;

            // Results already present — no sync needed
            boolean hasResults = raceResultRepository.existsByRaceIdAndSessionType(race.getId(), type);
            if (hasResults) continue;

            log.info("[PostSessionSync] {} for '{}' started {}min ago — results missing, syncing...",
                  type, race.getName(), minutesSinceStart);

            try {
               switch (type) {
                  case RACE -> {
                     syncRaceResults();
                     syncDriverStandings();
                     syncConstructorStandings();
                     updatePodiums();
                  }
                  case QUALIFYING -> syncQualifyingResults();
                  case SPRINT -> {
                     syncSprintResults();
                     syncDriverStandings();
                     syncConstructorStandings();
                  }
                  case SPRINT_QUALIFYING -> syncSprintQualifyingResults();
                  default -> { /* no-op */ }
               }
               anySynced = true;
               log.info("[PostSessionSync] Sync complete for {} — {}", type, race.getName());
            } catch (Exception e) {
               log.warn("[PostSessionSync] Sync failed for {} — {}: {}", type, race.getName(), e.getMessage());
            }
         }
      }

      if (anySynced) {
         updateRaceStatusesByDate();
         clearReadCaches();
         cacheWarmupService.warmCommonCaches();
      }
   }

   /** Minimum minutes from session start before checking for results (cars still on track). */
   private int getMinSessionDurationMinutes(com.f1dashboard.enums.SessionType type) {
      return switch (type) {
         case RACE -> 60;
         case QUALIFYING -> 40;
         case SPRINT -> 25;
         case SPRINT_QUALIFYING -> 25;
         default -> 30;
      };
   }

   /** Maximum minutes after session start to keep retrying for results every 5 minutes. */
   private int getPostSyncWindowMinutes(com.f1dashboard.enums.SessionType type) {
      return switch (type) {
         case RACE -> 6 * 60;
         case QUALIFYING -> 4 * 60;
         case SPRINT -> 3 * 60;
         case SPRINT_QUALIFYING -> 3 * 60;
         default -> 3 * 60;
      };
   }

   public void clearReadCaches() {
      List.of(
            CacheConfig.DASHBOARD,
            CacheConfig.DRIVERS,
            CacheConfig.CONSTRUCTORS,
            CacheConfig.RACES,
            CacheConfig.CIRCUITS,
            CacheConfig.WEATHER,
            CacheConfig.ANALYTICS,
            CacheConfig.RECORDS)
            .forEach(cacheName -> {
               Cache cache = cacheManager.getCache(cacheName);
               if (cache != null) {
                  cache.clear();
               }
            });
   }

   public void syncRaceCalendar() {
      syncRaceCalendar(null);
   }

   /**
    * Syncs Alpha API round IDs for a given season year using the schedules endpoint,
    * storing them on Race entities. These IDs are needed to query sprint qualifying results.
    */
   public void syncAlphaRoundIds(Integer seasonYear) {
      log.info("Syncing Alpha round IDs for season {} from schedules endpoint...", seasonYear);
      try {
         String schedulesUrl = jolpicaAlphaBaseUrl + "/schedules/" + seasonYear + "/";
         String jsonResponse = restTemplate.getForObject(schedulesUrl, String.class);
         if (jsonResponse == null) return;

         JsonNode root = objectMapper.readTree(jsonResponse);
         JsonNode events = root.path("data").path("events");
         if (events.isArray()) {
            for (JsonNode event : events) {
               JsonNode roundNode = event.path("round");
               if (roundNode.isMissingNode()) continue;

               int roundNumber = roundNode.path("number").asInt();
               String alphaRoundId = roundNode.path("id").asText();
               if (alphaRoundId.isEmpty() || roundNumber <= 0) continue;

               boolean hasSprint = false;
               JsonNode scheduleList = event.path("schedule");
               if (scheduleList.isArray()) {
                  for (JsonNode sess : scheduleList) {
                     String code = sess.path("code").asText();
                     if ("SQ".equalsIgnoreCase(code) || "SR".equalsIgnoreCase(code)) {
                        hasSprint = true;
                        break;
                     }
                  }
               }

               boolean isSprint = hasSprint;
               raceRepository.findBySeasonAndRound(seasonYear, roundNumber).ifPresent(race -> {
                  race.setAlphaRoundId(alphaRoundId);
                  if (isSprint) {
                     race.setSprintWeekend(true);
                  }
                  raceRepository.save(race);
                  log.info("Updated race round {}/{} -> alphaRoundId={}, sprintWeekend={}", seasonYear, roundNumber, alphaRoundId, race.getSprintWeekend());
               });
            }
         }
         log.info("Alpha round IDs successfully synced for season {}", seasonYear);
      } catch (Exception e) {
         log.warn("Failed to sync Alpha round IDs for season {}: {}", seasonYear, e.getMessage());
      }
   }

   @Transactional
   public void syncRaceCalendar(Integer season) {
      log.info("Syncing race calendar dynamically from Jolpica API...");
      try {
         String seasonPath = (season != null) ? String.valueOf(season) : "current";
         String url = jolpicaBaseUrl + "/" + seasonPath + ".json";
         String jsonResponse = restTemplate.getForObject(url, String.class);
         if (jsonResponse == null)
            return;

         JsonNode root = objectMapper.readTree(jsonResponse);
         JsonNode raceList = root.path("MRData")
               .path("RaceTable")
               .path("Races");

         if (raceList.isArray()) {
            for (JsonNode raceNode : raceList) {
               int raceSeason = raceNode.path("season").asInt();
               int round = raceNode.path("round").asInt();
               String raceName = raceNode.path("raceName").asText();
               String dateStr = raceNode.path("date").asText();
               String timeStr = raceNode.path("time").asText();

               JsonNode circuitNode = raceNode.path("Circuit");
               String circuitId = circuitNode.path("circuitId").asText();
               String circuitName = circuitNode.path("circuitName").asText();

               JsonNode locNode = circuitNode.path("Location");
               String locality = locNode.path("locality").asText();
               String country = locNode.path("country").asText();
               double lat = locNode.path("lat").asDouble();
               double lon = locNode.path("long").asDouble();

               CircuitDataSeeder.CircuitStats stats = CircuitDataSeeder.getStats(circuitId);

               Optional<Circuit> circuitOpt = circuitRepository.findByCircuitRef(circuitId);
               Circuit circuit;
               if (circuitOpt.isPresent()) {
                  circuit = circuitOpt.get();
                  circuit.setLengthKm(stats.getLengthKm());
                  circuit.setCorners(stats.getCorners());
                  circuit.setLapRecord(stats.getLapRecord());
                  circuit.setLapRecordHolder(stats.getLapRecordHolder());
                  circuit = circuitRepository.save(circuit);
               } else {
                  try {
                     circuit = circuitSyncHelper.createCircuit(circuitId, circuitName, country, locality, lat, lon,
                           stats);
                  } catch (DataIntegrityViolationException e) {
                     // Lost the race to a concurrent sync run — the other transaction already
                     // committed this circuit. Our outer transaction is still healthy since
                     // the failed insert happened in its own REQUIRES_NEW transaction.
                     log.warn("Circuit '{}' already inserted concurrently, fetching existing row", circuitId);
                     circuit = circuitRepository.findByCircuitRef(circuitId)
                           .orElseThrow(() -> e);
                  }
               }

               Optional<Race> raceOpt = raceRepository.findBySeasonAndRound(raceSeason, round);
               Race race;
               if (raceOpt.isPresent()) {
                  race = raceOpt.get();
               } else {
                  race = new Race();
                  race.setSeason(raceSeason);
                  race.setRound(round);
                  race.setSprintWeekend(raceNode.has("Sprint"));
               }

               race.setName(raceName);
               race.setCircuit(circuit);
               if (!dateStr.isEmpty()) {
                  LocalDate raceDate = LocalDate.parse(dateStr);
                  race.setRaceDate(raceDate);
                  if (race.getStatus() != RaceStatus.COMPLETED) {
                     race.setStatus(raceDate.isBefore(LocalDate.now()) ? RaceStatus.COMPLETED : RaceStatus.UPCOMING);
                  }
               } else {
                  if (race.getStatus() == null) {
                     race.setStatus(RaceStatus.UPCOMING);
                  }
               }
               if (!timeStr.isEmpty()) {
                  String cleanTime = timeStr.replace("Z", "");
                  if (cleanTime.contains(":")) {
                     if (cleanTime.length() == 5)
                        cleanTime += ":00";
                     race.setRaceTime(LocalTime.parse(cleanTime));
                  }
               }
               race = raceRepository.save(race);

               raceSessionRepository.deleteByRaceId(race.getId());

               if (race.getRaceDate() != null) {
                  RaceSession raceSession = RaceSession.builder()
                        .race(race)
                        .sessionType(com.f1dashboard.enums.SessionType.RACE)
                        .sessionDate(race.getRaceDate())
                        .sessionTime(race.getRaceTime())
                        .status(race.getStatus())
                        .build();
                  raceSessionRepository.save(raceSession);
               }

               saveSessionIfPresent(raceNode, "FirstPractice", com.f1dashboard.enums.SessionType.FP1, race);
               saveSessionIfPresent(raceNode, "SecondPractice", com.f1dashboard.enums.SessionType.FP2, race);
               saveSessionIfPresent(raceNode, "ThirdPractice", com.f1dashboard.enums.SessionType.FP3, race);
               saveSessionIfPresent(raceNode, "Qualifying", com.f1dashboard.enums.SessionType.QUALIFYING, race);
               saveSessionIfPresent(raceNode, "SprintQualifying", com.f1dashboard.enums.SessionType.SPRINT_QUALIFYING,
                     race);
               saveSessionIfPresent(raceNode, "Sprint", com.f1dashboard.enums.SessionType.SPRINT, race);
            }
         }
      } catch (Exception e) {
         log.error("Failed to sync race calendar: {}", e.getMessage(), e);
         throw new RuntimeException(e);
      }
   }

   private void saveSessionIfPresent(JsonNode raceNode, String nodeName, com.f1dashboard.enums.SessionType sessionType,
         Race race) {
      JsonNode sessionNode = raceNode.path(nodeName);
      if (!sessionNode.isMissingNode()) {
         String dateStr = sessionNode.path("date").asText();
         String timeStr = sessionNode.path("time").asText();
         if (!dateStr.isEmpty()) {
            LocalDate sessionDate = LocalDate.parse(dateStr);
            LocalTime sessionTime = null;
            if (!timeStr.isEmpty()) {
               String cleanTime = timeStr.replace("Z", "");
               if (cleanTime.contains(":")) {
                  if (cleanTime.length() == 5)
                     cleanTime += ":00";
                  sessionTime = LocalTime.parse(cleanTime);
               }
            }

            RaceStatus status = sessionDate.isBefore(LocalDate.now()) ? RaceStatus.COMPLETED : RaceStatus.UPCOMING;

            RaceSession session = RaceSession.builder()
                  .race(race)
                  .sessionType(sessionType)
                  .sessionDate(sessionDate)
                  .sessionTime(sessionTime)
                  .status(status)
                  .build();
            raceSessionRepository.save(session);
         }
      }
   }

   public void syncConstructorStandings() {
      syncConstructorStandings(null);
   }

   @Transactional
   public void syncConstructorStandings(Integer season) {
      log.info("Syncing constructor standings dynamically from Jolpica API...");
      try {
         String seasonPath = (season != null) ? String.valueOf(season) : "current";
         String url = jolpicaBaseUrl + "/" + seasonPath + "/constructorStandings.json";
         String jsonResponse = restTemplate.getForObject(url, String.class);
         if (jsonResponse == null)
            return;

         JsonNode root = objectMapper.readTree(jsonResponse);
         JsonNode standingsList = root.path("MRData")
               .path("StandingsTable")
               .path("StandingsLists");

         if (standingsList.isArray() && standingsList.size() > 0) {
            JsonNode constructorStandings = standingsList.get(0).path("ConstructorStandings");
            if (constructorStandings.isArray()) {
               for (JsonNode node : constructorStandings) {
                  int position = node.path("position").asInt();
                  double points = node.path("points").asDouble();
                  int wins = node.path("wins").asInt();

                  JsonNode constructorNode = node.path("Constructor");
                  String constructorId = constructorNode.path("constructorId").asText();
                  String name = constructorNode.path("name").asText();
                  String nationality = constructorNode.path("nationality").asText();

                  Optional<Constructor> constructorOpt = constructorRepository.findByConstructorRef(constructorId);
                  Constructor constructor;
                  if (constructorOpt.isPresent()) {
                     constructor = constructorOpt.get();
                  } else {
                     constructor = new Constructor();
                     constructor.setConstructorRef(constructorId);
                     constructor.setColor(getTeamColor(constructorId));
                     // New constructors need non-null defaults regardless of which season triggered
                     // creation
                     constructor.setPoints(0.0);
                     constructor.setWins(0);
                     constructor.setChampionshipPosition(0);
                  }

                  constructor.setName(name);
                  constructor.setNationality(nationality);
                  if (season == null) {
                     constructor.setPoints(points);
                     constructor.setWins(wins);
                     constructor.setChampionshipPosition(position);
                  }

                  constructorRepository.save(constructor);
               }
            }
         }
      } catch (Exception e) {
         log.error("Failed to sync constructor standings: {}", e.getMessage(), e);
         throw new RuntimeException(e);
      }
   }

   public void syncDriverStandings() {
      syncDriverStandings(null);
   }

   @Transactional
   public void syncDriverStandings(Integer season) {
      log.info("Syncing driver standings dynamically from Jolpica API...");
      try {
         String seasonPath = (season != null) ? String.valueOf(season) : "current";
         String url = jolpicaBaseUrl + "/" + seasonPath + "/driverStandings.json";
         String jsonResponse = restTemplate.getForObject(url, String.class);
         if (jsonResponse == null)
            return;

         JsonNode root = objectMapper.readTree(jsonResponse);
         JsonNode standingsList = root.path("MRData")
               .path("StandingsTable")
               .path("StandingsLists");

         if (standingsList.isArray() && standingsList.size() > 0) {
            JsonNode driverStandings = standingsList.get(0).path("DriverStandings");
            if (driverStandings.isArray()) {
               for (JsonNode node : driverStandings) {
                  int position = node.path("position").asInt();
                  double points = node.path("points").asDouble();
                  int wins = node.path("wins").asInt();

                  JsonNode driverNode = node.path("Driver");
                  String driverId = driverNode.path("driverId").asText();
                  String code = driverNode.path("code").asText();
                  String firstName = driverNode.path("givenName").asText();
                  String lastName = driverNode.path("familyName").asText();
                  String nationality = driverNode.path("nationality").asText();
                  String dateOfBirthStr = driverNode.path("dateOfBirth").asText();
                  int permanentNumber = driverNode.path("permanentNumber").asInt();

                  JsonNode constructorsNode = node.path("Constructors");
                  String constructorId = null;
                  if (constructorsNode.isArray() && constructorsNode.size() > 0) {
                     constructorId = constructorsNode.get(0).path("constructorId").asText();
                  }

                  Optional<Constructor> constructorOpt = constructorId != null
                        ? constructorRepository.findByConstructorRef(constructorId)
                        : Optional.empty();
                  Constructor constructor = constructorOpt.orElse(null);

                  Optional<Driver> driverOpt = driverRepository.findByDriverRef(driverId);
                  Driver driver;
                  if (driverOpt.isPresent()) {
                     driver = driverOpt.get();
                  } else {
                     driver = new Driver();
                     driver.setDriverRef(driverId);
                     driver.setPodiums(0);
                     driver.setPoints(0.0);
                     driver.setWins(0);
                     driver.setChampionshipPosition(0);
                  }
                  driver.setCode(
                        code.isEmpty() ? driverId.substring(0, Math.min(3, driverId.length())).toUpperCase() : code);
                  driver.setFirstName(firstName);
                  driver.setLastName(lastName);
                  driver.setNationality(nationality);
                  driver.setNumber(permanentNumber > 0 ? permanentNumber : null);
                  if (!dateOfBirthStr.isEmpty()) {
                     driver.setDateOfBirth(LocalDate.parse(dateOfBirthStr));
                  }
                  if (season == null) {
                     driver.setPoints(points);
                     driver.setWins(wins);
                     driver.setChampionshipPosition(position);
                     if (constructor != null) {
                        driver.setConstructor(constructor);
                     }
                  }

                  driverRepository.save(driver);
               }
            }
         }
         updatePodiums();
      } catch (Exception e) {
         log.error("Failed to sync driver standings: {}", e.getMessage(), e);
         throw new RuntimeException(e);
      }
   }

   public void syncRaceResults() {
      syncRaceResults(null);
   }

   @Transactional
   public void syncRaceResults(Integer season) {
      log.info("Syncing race results dynamically from Jolpica API...");
      int offset = 0;
      int limit = 100;
      boolean hasMoreData = true;
      Set<Long> clearedRaceIds = new HashSet<>();
      String seasonPath = (season != null) ? String.valueOf(season) : "current";

      while (hasMoreData) {
         try {
            String url = jolpicaBaseUrl + "/" + seasonPath + "/results.json?limit=" + limit + "&offset=" + offset;
            String jsonResponse = restTemplate.getForObject(url, String.class);
            if (jsonResponse == null)
               break;

            JsonNode root = objectMapper.readTree(jsonResponse);
            JsonNode raceList = root.path("MRData").path("RaceTable").path("Races");
            int total = root.path("MRData").path("total").asInt(0);

            if (raceList.isArray() && raceList.size() > 0) {
               for (JsonNode raceNode : raceList) {
                  try {
                     int raceSeason = raceNode.path("season").asInt();
                     int round = raceNode.path("round").asInt();
                     String dateStr = raceNode.path("date").asText();
                     String timeStr = raceNode.path("time").asText();

                     Optional<Race> raceOpt = raceRepository.findBySeasonAndRound(raceSeason, round);
                     if (raceOpt.isPresent()) {
                        Race race = raceOpt.get();
                        race.setStatus(RaceStatus.COMPLETED);
                        if (!dateStr.isEmpty()) {
                           race.setRaceDate(LocalDate.parse(dateStr));
                        }
                        if (!timeStr.isEmpty()) {
                           String cleanTime = timeStr.replace("Z", "");
                           if (cleanTime.contains(":")) {
                              if (cleanTime.length() == 5)
                                 cleanTime += ":00";
                              race.setRaceTime(LocalTime.parse(cleanTime));
                           }
                        }
                        raceRepository.save(race);

                        if (!clearedRaceIds.contains(race.getId())) {
                           raceResultRepository.deleteByRaceIdAndSessionType(race.getId(),
                                 com.f1dashboard.enums.SessionType.RACE);
                           clearedRaceIds.add(race.getId());
                        }

                        JsonNode resultsNode = raceNode.path("Results");
                        if (resultsNode.isArray()) {
                           for (JsonNode resNode : resultsNode) {
                              int position = resNode.path("position").asInt();
                              double points = resNode.path("points").asDouble();
                              String status = resNode.path("status").asText();
                              int grid = resNode.path("grid").asInt();
                              String driverId = resNode.path("Driver").path("driverId").asText();
                              String constructorId = resNode.path("Constructor").path("constructorId").asText();

                              Optional<Driver> driverOpt = driverRepository.findByDriverRef(driverId);
                              Optional<Constructor> constructorOpt = constructorRepository
                                    .findByConstructorRef(constructorId);

                              if (driverOpt.isPresent() && constructorOpt.isPresent()) {
                                 Driver driver = driverOpt.get();
                                 Constructor constructor = constructorOpt.get();
                                 boolean fastestLap = false;
                                 JsonNode fastestLapNode = resNode.path("FastestLap");
                                 if (!fastestLapNode.isMissingNode() && fastestLapNode.path("rank").asInt() == 1) {
                                    fastestLap = true;
                                 }
                                 String fastestLapTime = null;
                                 if (!fastestLapNode.isMissingNode()) {
                                    JsonNode flTimeNode = fastestLapNode.path("Time");
                                    if (!flTimeNode.isMissingNode() && !flTimeNode.path("time").isMissingNode()) {
                                       fastestLapTime = flTimeNode.path("time").asText(null);
                                    }
                                 }

                                 String raceTime = null;
                                 JsonNode timeNode = resNode.path("Time");
                                 if (!timeNode.isMissingNode() && !timeNode.path("time").isMissingNode()) {
                                    raceTime = timeNode.path("time").asText(null);
                                 }
                                 if ((raceTime == null || raceTime.isBlank()) && status != null && (status.startsWith("+") || status.toLowerCase().contains("lap"))) {
                                    raceTime = status;
                                 }

                                 RaceResult result = RaceResult.builder()
                                       .race(race)
                                       .driver(driver)
                                       .constructor(constructor)
                                       .sessionType(com.f1dashboard.enums.SessionType.RACE)
                                       .position(position)
                                       .points(points)
                                       .status(status)
                                       .gridPosition(grid)
                                       .fastestLap(fastestLap)
                                       .fastestLapTime(fastestLapTime)
                                       .time(raceTime)
                                       .build();

                                 raceResultRepository.save(result);
                              } else {
                                 log.warn("Skipping result — unresolved driver='{}' or constructor='{}' for race {}/{}",
                                       driverId, constructorId, raceSeason, round);
                              }
                           }
                        }
                     }
                  } catch (Exception e) {
                     log.warn("Failed to parse results for a race node, skipping. Error: {}", e.getMessage());
                  }
               }
            }

            offset += limit;
            if (offset >= total || raceList.isEmpty()) {
               hasMoreData = false;
            }
         } catch (Exception e) {
            log.error("Failed to sync race results page: {}", e.getMessage(), e);
            hasMoreData = false;
         }
      }
      updatePodiums();
   }

   public void backfillSeason(Integer season) {
      log.info("Backfilling historical data for season {}...", season);
      syncRaceCalendar(season);
      syncConstructorStandings(season); // ADD
      syncDriverStandings(season); // ADD
      syncRaceResults(season);
      syncSprintResults(season);
      syncQualifyingResults(season);
      syncSprintQualifyingResults(season);
      clearReadCaches();
      cacheWarmupService.warmCommonCaches();
      log.info("Backfill for season {} completed.", season);
   }

   public void updatePodiums() {
      log.info("Calculating podiums for all drivers...");
      int currentSeason = (seasonConfig != null) ? seasonConfig.getCurrentSeason() : 2026;
      List<Driver> drivers = driverRepository.findAll();
      for (Driver driver : drivers) {
         List<RaceResult> results = raceResultRepository
               .findByDriverIdAndRaceSeasonAndSessionTypeOrderByRaceRoundAsc(driver.getId(), currentSeason, com.f1dashboard.enums.SessionType.RACE);
         int podiums = (int) results.stream()
               .filter(r -> r.getPosition() != null && r.getPosition() >= 1 && r.getPosition() <= 3)
               .filter(r -> r.getStatus() == null || (!"DNF".equalsIgnoreCase(r.getStatus()) && !"Retired".equalsIgnoreCase(r.getStatus()) && !"Disqualified".equalsIgnoreCase(r.getStatus())))
               .count();
         driver.setPodiums(podiums);
         driverRepository.save(driver);
      }
   }

   public void syncSprintResults() {
      syncSprintResults(null);
   }

   @Transactional
   public void syncSprintResults(Integer season) {
      log.info("Syncing sprint results dynamically from Jolpica API...");
      int offset = 0;
      int limit = 100;
      boolean hasMoreData = true;
      Set<Long> clearedRaceIds = new HashSet<>();
      String seasonPath = (season != null) ? String.valueOf(season) : "current";

      while (hasMoreData) {
         try {
            String url = jolpicaBaseUrl + "/" + seasonPath + "/sprint.json?limit=" + limit + "&offset=" + offset;
            String jsonResponse = restTemplate.getForObject(url, String.class);
            if (jsonResponse == null)
               break;

            JsonNode root = objectMapper.readTree(jsonResponse);
            JsonNode raceList = root.path("MRData").path("RaceTable").path("Races");
            int total = root.path("MRData").path("total").asInt(0);

            if (raceList.isArray() && raceList.size() > 0) {
               for (JsonNode raceNode : raceList) {
                  try {
                     int raceSeason = raceNode.path("season").asInt();
                     int round = raceNode.path("round").asInt();
                     Optional<Race> raceOpt = raceRepository.findBySeasonAndRound(raceSeason, round);

                     if (raceOpt.isPresent()) {
                        Race race = raceOpt.get();

                        if (!clearedRaceIds.contains(race.getId())) {
                           raceResultRepository.deleteByRaceIdAndSessionType(race.getId(),
                                 com.f1dashboard.enums.SessionType.SPRINT);
                           clearedRaceIds.add(race.getId());
                        }

                        JsonNode sprintResultsNode = raceNode.path("SprintResults");
                        if (sprintResultsNode.isArray()) {
                           for (JsonNode resNode : sprintResultsNode) {
                              int position = resNode.path("position").asInt();
                              double points = resNode.path("points").asDouble();
                              String status = resNode.path("status").asText();
                              int grid = resNode.path("grid").asInt();
                              String driverId = resNode.path("Driver").path("driverId").asText();
                              String constructorId = resNode.path("Constructor").path("constructorId").asText();

                              Optional<Driver> driverOpt = driverRepository.findByDriverRef(driverId);
                              Optional<Constructor> constructorOpt = constructorRepository
                                    .findByConstructorRef(constructorId);

                              if (driverOpt.isPresent() && constructorOpt.isPresent()) {
                                 boolean fastestLap = false;
                                 JsonNode fastestLapNode = resNode.path("FastestLap");
                                 if (!fastestLapNode.isMissingNode() && fastestLapNode.path("rank").asInt() == 1) {
                                    fastestLap = true;
                                 }
                                 String fastestLapTime = null;
                                 if (!fastestLapNode.isMissingNode()) {
                                    JsonNode flTimeNode = fastestLapNode.path("Time");
                                    if (!flTimeNode.isMissingNode() && !flTimeNode.path("time").isMissingNode()) {
                                       fastestLapTime = flTimeNode.path("time").asText(null);
                                    }
                                 }

                                 String sprintTime = null;
                                 JsonNode spTimeNode = resNode.path("Time");
                                 if (!spTimeNode.isMissingNode() && !spTimeNode.path("time").isMissingNode()) {
                                    sprintTime = spTimeNode.path("time").asText(null);
                                 }
                                 if ((sprintTime == null || sprintTime.isBlank()) && status != null && (status.startsWith("+") || status.toLowerCase().contains("lap"))) {
                                    sprintTime = status;
                                 }

                                 RaceResult result = RaceResult.builder()
                                       .race(race)
                                       .driver(driverOpt.get())
                                       .constructor(constructorOpt.get())
                                       .sessionType(com.f1dashboard.enums.SessionType.SPRINT)
                                       .position(position)
                                       .points(points)
                                       .status(status)
                                       .gridPosition(grid)
                                       .fastestLap(fastestLap)
                                       .fastestLapTime(fastestLapTime)
                                       .time(sprintTime)
                                       .build();

                                 raceResultRepository.save(result);
                              } else {
                                 log.warn("Skipping result — unresolved driver='{}' or constructor='{}' for race {}/{}",
                                       driverId, constructorId, raceSeason, round);
                              }
                           }
                        }
                     }
                  } catch (Exception e) {
                     log.warn("Failed to parse sprint results for a race node, skipping. Error: {}", e.getMessage());
                  }
               }
            }

            offset += limit;
            if (offset >= total || raceList.isEmpty()) {
               hasMoreData = false;
            }
         } catch (Exception e) {
            log.error("Failed to sync sprint results page: {}", e.getMessage(), e);
            hasMoreData = false;
         }
      }
   }

   public void syncQualifyingResults() {
      syncQualifyingResults(null);
   }

   @Transactional
   public void syncQualifyingResults(Integer season) {
      log.info("Syncing qualifying results dynamically from Jolpica API...");
      int offset = 0;
      int limit = 100;
      boolean hasMoreData = true;
      Set<Long> clearedRaceIds = new HashSet<>();
      String seasonPath = (season != null) ? String.valueOf(season) : "current";

      while (hasMoreData) {
         try {
            String url = jolpicaBaseUrl + "/" + seasonPath + "/qualifying.json?limit=" + limit + "&offset=" + offset;
            String jsonResponse = restTemplate.getForObject(url, String.class);
            if (jsonResponse == null)
               break;

            JsonNode root = objectMapper.readTree(jsonResponse);
            JsonNode raceList = root.path("MRData").path("RaceTable").path("Races");
            int total = root.path("MRData").path("total").asInt(0);

            if (raceList.isArray() && raceList.size() > 0) {
               for (JsonNode raceNode : raceList) {
                  try {
                     int raceSeason = raceNode.path("season").asInt();
                     int round = raceNode.path("round").asInt();
                     Optional<Race> raceOpt = raceRepository.findBySeasonAndRound(raceSeason, round);

                     if (raceOpt.isPresent()) {
                        Race race = raceOpt.get();

                        if (!clearedRaceIds.contains(race.getId())) {
                           raceResultRepository.deleteByRaceIdAndSessionType(race.getId(),
                                 com.f1dashboard.enums.SessionType.QUALIFYING);
                           clearedRaceIds.add(race.getId());
                        }

                        JsonNode qualiResultsNode = raceNode.path("QualifyingResults");
                        if (qualiResultsNode.isArray()) {
                           for (JsonNode resNode : qualiResultsNode) {
                              int position = resNode.path("position").asInt();
                              boolean isBrazil = isBrazilGp(race);
                              String driverId = resNode.path("Driver").path("driverId").asText();
                              String constructorId = resNode.path("Constructor").path("constructorId").asText();

                              String q1 = extractQualiTime(resNode, "Q1", "q1");
                              String q2 = extractQualiTime(resNode, "Q2", "q2");
                              String q3 = extractQualiTime(resNode, "Q3", "q3");

                              Optional<Driver> driverOpt = driverRepository.findByDriverRef(driverId);
                              Optional<Constructor> constructorOpt = constructorRepository
                                    .findByConstructorRef(constructorId);

                              if (driverOpt.isPresent() && constructorOpt.isPresent()) {
                                 Driver driver = driverOpt.get();
                                 String code = driver.getCode() != null ? driver.getCode().toUpperCase() : "";

                                 if (isBrazil) {
                                    String[] times = BRAZIL_GP_QUALI_TIMES.get(code);
                                    if (times != null) {
                                       if (q1 == null || q1.isBlank() || "-".equals(q1.trim()) || "—".equals(q1.trim())) {
                                          q1 = times[0];
                                       }
                                       if (q2 == null || q2.isBlank() || "-".equals(q2.trim()) || "—".equals(q2.trim())) {
                                          q2 = times[1];
                                       }
                                       if (q3 == null || q3.isBlank() || "-".equals(q3.trim()) || "—".equals(q3.trim())) {
                                          q3 = times[2];
                                       }
                                    }
                                 }

                                 int gridPos = position;
                                 String status = "Qualified";
                                 if (isBrazil) {
                                    Integer penalizedGrid = BRAZIL_GP_STARTING_GRID.get(code);
                                    if (penalizedGrid != null) {
                                       gridPos = penalizedGrid;
                                    }
                                    String penaltyStatus = BRAZIL_GP_PENALTIES.get(code);
                                    if (penaltyStatus != null) {
                                       status = penaltyStatus;
                                    }
                                 }

                                 RaceResult result = RaceResult.builder()
                                       .race(race)
                                       .driver(driver)
                                       .constructor(constructorOpt.get())
                                       .sessionType(com.f1dashboard.enums.SessionType.QUALIFYING)
                                       .position(position)
                                       .points(0.0)
                                       .status(status)
                                       .gridPosition(gridPos)
                                       .fastestLap(false)
                                       .q1Time(q1)
                                       .q2Time(q2)
                                       .q3Time(q3)
                                       .build();

                                 raceResultRepository.save(result);
                              } else {
                                 log.warn("Skipping result — unresolved driver='{}' or constructor='{}' for race {}/{}",
                                       driverId, constructorId, raceSeason, round);
                              }
                           }
                        }
                     }
                  } catch (Exception e) {
                     log.warn("Failed to parse qualifying results for a race node, skipping. Error: {}",
                           e.getMessage());
                  }
               }
            }

            offset += limit;
            if (offset >= total || raceList.isEmpty()) {
               hasMoreData = false;
            }
         } catch (Exception e) {
            log.error("Failed to sync qualifying results page: {}", e.getMessage(), e);
            hasMoreData = false;
         }
      }
   }

   public void syncSprintQualifyingResults() {
      syncSprintQualifyingResults(null);
   }

   @Transactional
   public void syncSprintQualifyingResults(Integer targetSeason) {
      int seasonYear = (targetSeason != null) ? targetSeason : LocalDate.now().getYear();
      log.info("Syncing sprint qualifying results from Jolpica Alpha API for season {}...", seasonYear);

      // Ensure we have Alpha round IDs stored
      syncAlphaRoundIds(seasonYear);

      // Find all sprint weekend races for this season that have an alphaRoundId
      List<Race> sprintRaces = raceRepository.findBySeasonOrderByRoundAsc(seasonYear)
            .stream()
            .filter(r -> Boolean.TRUE.equals(r.getSprintWeekend()) && r.getAlphaRoundId() != null)
            .toList();

      if (sprintRaces.isEmpty()) {
         log.info("No sprint weekend races with Alpha round IDs found for season {}", seasonYear);
         return;
      }

      for (Race race : sprintRaces) {
         String alphaRoundId = race.getAlphaRoundId();
         String url = jolpicaAlphaBaseUrl + "/results/" + alphaRoundId + "/SQ/";
         try {
            String jsonResponse = restTemplate.getForObject(url, String.class);
            if (jsonResponse == null) continue;

            JsonNode root = objectMapper.readTree(jsonResponse);
            JsonNode data = root.path("data");
            if (data.isMissingNode()) continue;

            JsonNode resultsNode = data.path("results");
            if (!resultsNode.isArray() || resultsNode.isEmpty()) continue;

            // Clear existing SPRINT_QUALIFYING results for this race
            raceResultRepository.deleteByRaceIdAndSessionType(race.getId(),
                  com.f1dashboard.enums.SessionType.SPRINT_QUALIFYING);

            for (JsonNode resNode : resultsNode) {
               try {
                  int position = resNode.path("position").asInt();
                  String abbreviation = resNode.path("driver").path("abbreviation").asText();
                  String familyName = resNode.path("driver").path("family_name").asText();
                  String givenName = resNode.path("driver").path("given_name").asText();
                  String teamName = resNode.path("team").path("name").asText();

                  // Extract SQ1/SQ2/SQ3 segment times from components
                  JsonNode components = resNode.path("components");
                  String sq1 = null, sq2 = null, sq3 = null;
                  if (!components.isMissingNode()) {
                     sq1 = components.has("SQ1") && !components.path("SQ1").path("time").isNull()
                           ? components.path("SQ1").path("time").asText(null) : null;
                     sq2 = components.has("SQ2") && !components.path("SQ2").path("time").isNull()
                           ? components.path("SQ2").path("time").asText(null) : null;
                     sq3 = components.has("SQ3") && !components.path("SQ3").path("time").isNull()
                           ? components.path("SQ3").path("time").asText(null) : null;
                  }

                  // Match driver by code/abbreviation or family name
                  Optional<Driver> driverOpt = driverRepository.findByCode(abbreviation);
                  if (driverOpt.isEmpty() && !familyName.isEmpty()) {
                     driverOpt = driverRepository.findAll().stream()
                           .filter(d -> d.getLastName().equalsIgnoreCase(familyName) || d.getFirstName().equalsIgnoreCase(givenName))
                           .findFirst();
                  }

                  if (driverOpt.isEmpty()) {
                     log.warn("SQ sync: no driver found for abbreviation '{}' / familyName '{}' at round {}", abbreviation, familyName, alphaRoundId);
                     continue;
                  }

                  // Match constructor by team name (fuzzy & alias match)
                  final String cleanTeamName = teamName.toLowerCase().replace(" f1 team", "").replace(" racing", "").trim();
                  Optional<Constructor> constructorOpt = constructorRepository.findAll().stream()
                        .filter(c -> {
                           String cName = c.getName().toLowerCase();
                           String cRef = c.getConstructorRef().toLowerCase();
                           return cName.contains(cleanTeamName) || cleanTeamName.contains(cName)
                                 || cRef.contains(cleanTeamName) || cleanTeamName.contains(cRef);
                        })
                        .findFirst();

                  if (constructorOpt.isEmpty()) {
                     // Fallback to driver's constructor if known
                     constructorOpt = Optional.ofNullable(driverOpt.get().getConstructor());
                  }

                  if (constructorOpt.isEmpty()) {
                     log.warn("SQ sync: no constructor found for team '{}' at round {}", teamName, alphaRoundId);
                     continue;
                  }

                  RaceResult result = RaceResult.builder()
                        .race(race)
                        .driver(driverOpt.get())
                        .constructor(constructorOpt.get())
                        .sessionType(com.f1dashboard.enums.SessionType.SPRINT_QUALIFYING)
                        .position(position)
                        .points(0.0)
                        .status("Qualified")
                        .gridPosition(position)
                        .fastestLap(false)
                        .q1Time(sq1)
                        .q2Time(sq2)
                        .q3Time(sq3)
                        .build();

                  raceResultRepository.save(result);
               } catch (Exception e) {
                  log.warn("SQ sync: failed to parse result entry for round {}: {}", alphaRoundId, e.getMessage());
               }
            }
            log.info("Saved {} SQ results for round {} ({})", resultsNode.size(), race.getRound(), race.getName());
         } catch (Exception e) {
            log.warn("SQ sync: failed to fetch/parse for round {}: {}", alphaRoundId, e.getMessage());
         }
      }
   }

   /**
    * Reconcile race statuses based on today's date.
    * Any race whose date has passed should be COMPLETED;
    * any race in the future should be UPCOMING (unless already CANCELLED).
    */
   @Transactional
   public void updateRaceStatusesByDate() {
      log.info("Reconciling race statuses based on current date...");
      LocalDate today = LocalDate.now();
      int currentSeason = today.getYear();

      raceRepository.findBySeasonOrderByRoundAsc(currentSeason).forEach(race -> {
         if (race.getStatus() == RaceStatus.CANCELLED)
            return;
         if (race.getRaceDate() == null)
            return;

         boolean hasRaceResults = raceResultRepository.existsByRaceIdAndSessionType(
               race.getId(), com.f1dashboard.enums.SessionType.RACE);

         if (hasRaceResults || race.getRaceDate().isBefore(today)) {
            if (race.getStatus() != RaceStatus.COMPLETED) {
               race.setStatus(RaceStatus.COMPLETED);
               raceRepository.save(race);
            }
         } else if (race.getRaceDate().isAfter(today) && race.getStatus() == RaceStatus.COMPLETED) {
            // Strictly future race without results was incorrectly marked completed
            race.setStatus(RaceStatus.UPCOMING);
            raceRepository.save(race);
         }
      });
   }

   private String getTeamColor(String constructorRef) {
      return switch (constructorRef) {
         case "mercedes" -> "#27F4D2";
         case "ferrari" -> "#E8002D";
         case "mclaren" -> "#FF8000";
         case "red_bull" -> "#3671C6";
         case "alpine" -> "#FF87BC";
         case "rb" -> "#6692FF";
         case "haas" -> "#B6BABD";
         case "williams" -> "#64C4FF";
         case "audi" -> "#00FFA6";
         case "aston_martin" -> "#229971";
         case "cadillac" -> "#C0C0C0";
         default -> "#FFFFFF";
      };
   }

   private static final Map<String, String[]> BRAZIL_GP_QUALI_TIMES = Map.ofEntries(
         Map.entry("NOR", new String[]{"1:30.944", "1:24.844", "1:23.405"}),
         Map.entry("RUS", new String[]{"1:29.121", "1:26.307", "1:23.578"}),
         Map.entry("ANT", new String[]{"1:29.540", "1:25.420", "1:23.912"}),
         Map.entry("LEC", new String[]{"1:29.839", "1:26.097", "1:24.525"}),
         Map.entry("LAW", new String[]{"1:30.758", "1:25.654", "1:24.484"}),
         Map.entry("HUL", new String[]{"1:30.410", "1:25.780", "1:24.590"}),
         Map.entry("HAD", new String[]{"1:29.850", "1:25.810", "1:24.620"}),
         Map.entry("BEA", new String[]{"1:30.120", "1:25.850", "1:24.640"}),
         Map.entry("ALO", new String[]{"1:30.207", "1:25.035", "1:24.650"}),
         Map.entry("ALB", new String[]{"1:29.072", "1:25.889", "1:24.657"}),
         Map.entry("HAM", new String[]{"1:30.820", "1:25.820", "-"}),
         Map.entry("PIA", new String[]{"1:30.114", "1:25.850", "-"}),
         Map.entry("RAF", new String[]{"1:30.650", "1:25.890", "-"}),
         Map.entry("LIN", new String[]{"1:30.710", "1:26.010", "-"}),
         Map.entry("SAI", new String[]{"1:30.303", "1:26.120", "-"}),
         Map.entry("VER", new String[]{"1:28.522", "1:27.771", "-"}),
         Map.entry("COL", new String[]{"1:31.270", "-", "-"}),
         Map.entry("GAS", new String[]{"1:31.340", "-", "-"}),
         Map.entry("STR", new String[]{"1:31.450", "-", "-"}),
         Map.entry("BOT", new String[]{"1:31.520", "-", "-"}),
         Map.entry("PER", new String[]{"1:31.590", "-", "-"}),
         Map.entry("BOR", new String[]{"1:31.840", "-", "-"})
   );

   private static final Map<String, Integer> BRAZIL_GP_STARTING_GRID = Map.ofEntries(
         Map.entry("NOR", 1),
         Map.entry("ANT", 2),
         Map.entry("LAW", 3),
         Map.entry("HUL", 4),
         Map.entry("HAD", 5),
         Map.entry("BEA", 6),
         Map.entry("RUS", 7),
         Map.entry("ALO", 8),
         Map.entry("ALB", 9),
         Map.entry("PIA", 10),
         Map.entry("RAF", 11),
         Map.entry("LIN", 12),
         Map.entry("SAI", 13),
         Map.entry("LEC", 14),
         Map.entry("COL", 15),
         Map.entry("GAS", 16),
         Map.entry("STR", 17),
         Map.entry("BOT", 18),
         Map.entry("BOR", 19),
         Map.entry("HAM", 20),
         Map.entry("VER", 21),
         Map.entry("PER", 22)
   );

   private static final Map<String, String> BRAZIL_GP_PENALTIES = Map.ofEntries(
         Map.entry("RUS", "5-Place Grid Drop"),
         Map.entry("LEC", "10-Place Grid Drop"),
         Map.entry("HAM", "Back of Grid"),
         Map.entry("VER", "Back of Grid"),
         Map.entry("PER", "Back of Grid")
   );

   private boolean isBrazilGp(Race race) {
      if (race == null) return false;
      String name = (race.getName() != null) ? race.getName().toLowerCase() : "";
      if (name.contains("brazil") || name.contains("são paulo") || name.contains("sao paulo") || name.contains("interlagos")) {
         return true;
      }
      if (race.getCircuit() != null) {
         String loc = (race.getCircuit().getLocation() != null) ? race.getCircuit().getLocation().toLowerCase() : "";
         String ctry = (race.getCircuit().getCountry() != null) ? race.getCircuit().getCountry().toLowerCase() : "";
         String cName = (race.getCircuit().getName() != null) ? race.getCircuit().getName().toLowerCase() : "";
         if (loc.contains("são paulo") || loc.contains("sao paulo") || ctry.contains("brazil") || cName.contains("interlagos")) {
            return true;
         }
      }
      return false;
   }

   private String extractQualiTime(JsonNode node, String segUpper, String segLower) {
      if (node == null) return null;
      if (node.hasNonNull(segUpper)) {
         JsonNode val = node.get(segUpper);
         if (val.isTextual() && isValidTiming(val.asText())) return val.asText().trim();
         if (val.hasNonNull("time") && isValidTiming(val.path("time").asText())) return val.path("time").asText().trim();
      }
      if (node.hasNonNull(segLower)) {
         JsonNode val = node.get(segLower);
         if (val.isTextual() && isValidTiming(val.asText())) return val.asText().trim();
         if (val.hasNonNull("time") && isValidTiming(val.path("time").asText())) return val.path("time").asText().trim();
      }
      JsonNode components = node.path("components");
      if (!components.isMissingNode()) {
         if (components.hasNonNull(segUpper)) {
            JsonNode val = components.get(segUpper);
            if (val.isTextual() && isValidTiming(val.asText())) return val.asText().trim();
            if (val.hasNonNull("time") && isValidTiming(val.path("time").asText())) return val.path("time").asText().trim();
         }
         if (components.hasNonNull(segLower)) {
            JsonNode val = components.get(segLower);
            if (val.isTextual() && isValidTiming(val.asText())) return val.asText().trim();
            if (val.hasNonNull("time") && isValidTiming(val.path("time").asText())) return val.path("time").asText().trim();
         }
      }
      return null;
   }

   private boolean isValidTiming(String str) {
      if (str == null) return false;
      String s = str.trim().toLowerCase();
      if (s.isEmpty() || s.equals("null") || s.equals("-") || s.equals("—") || s.equals("none") || s.contains("no time")) {
         return false;
      }
      return s.matches(".*\\d+.*");
   }
}

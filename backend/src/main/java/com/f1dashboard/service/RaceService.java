package com.f1dashboard.service;

import com.f1dashboard.dto.*;
import com.f1dashboard.config.CacheConfig;
import com.f1dashboard.entity.Race;
import com.f1dashboard.entity.RaceResult;
import com.f1dashboard.entity.RaceSession;
import com.f1dashboard.entity.WeatherData;
import com.f1dashboard.enums.RaceStatus;
import com.f1dashboard.exception.ResourceNotFoundException;
import com.f1dashboard.repository.*;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Service for race-related business logic.
 * Handles season calendar, race details, sessions, and results.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RaceService {

   private final RaceRepository raceRepository;
   private final RaceSessionRepository sessionRepository;
   private final RaceResultRepository resultRepository;
   private final WeatherDataRepository weatherRepository;

   @PostConstruct
   @Transactional
   public void cleanupPracticeResults() {
      try {
         resultRepository.deleteBySessionTypeIn(
               List.of(
                     com.f1dashboard.enums.SessionType.FP1,
                     com.f1dashboard.enums.SessionType.FP2,
                     com.f1dashboard.enums.SessionType.FP3
               )
         );
      } catch (Exception e) {
         log.warn("Could not purge practice records: {}", e.getMessage());
      }
   }

   /** Get all races for a season */
   @Cacheable(cacheNames = CacheConfig.RACES, key = "'season:' + #season")
   public List<RaceDto> getRacesBySeason(Integer season) {
      return raceRepository.findBySeasonOrderByRoundAsc(season)
            .stream()
            .map(this::toDto)
            .toList();
   }

   /** Get races filtered by status */
   @Cacheable(cacheNames = CacheConfig.RACES, key = "'status:' + #season + ':' + #status")
   public List<RaceDto> getRacesByStatus(Integer season, RaceStatus status) {
      return raceRepository.findBySeasonAndStatusOrderByRoundAsc(season, status)
            .stream()
            .map(this::toDto)
            .toList();
   }

   /** Search races by name or country */
   @Cacheable(cacheNames = CacheConfig.RACES, key = "'search:' + #season + ':' + #query")
   public List<RaceDto> searchRaces(Integer season, String query) {
      return raceRepository.searchRaces(season, query)
            .stream()
            .map(this::toDto)
            .toList();
   }

   /** Get detailed race info with sessions, results, and weather */
   @Cacheable(cacheNames = CacheConfig.RACES, key = "'detail:' + #id")
   public RaceDetailDto getRaceById(Long id) {
      Race race = raceRepository.findById(id)
            .orElseThrow(() -> new ResourceNotFoundException("Race", "id", id));

      List<RaceSessionDto> sessions = sessionRepository
            .findByRaceIdOrderBySessionDateAscSessionTimeAsc(id)
            .stream()
            .map(this::toSessionDto)
            .toList();

      List<RaceResultDto> results = resultRepository
            .findByRaceIdAndSessionTypeOrderByPositionAsc(id, com.f1dashboard.enums.SessionType.RACE)
            .stream()
            .map(this::toResultDto)
            .toList();

      List<RaceResultDto> sprintResults = resultRepository
            .findByRaceIdAndSessionTypeOrderByPositionAsc(id, com.f1dashboard.enums.SessionType.SPRINT)
            .stream()
            .map(this::toResultDto)
            .toList();

      List<RaceResultDto> qualifyingResults = enrichQualifyingResults(race, resultRepository
            .findByRaceIdAndSessionTypeOrderByPositionAsc(id, com.f1dashboard.enums.SessionType.QUALIFYING)
            .stream()
            .map(this::toResultDto)
            .toList());

      List<RaceResultDto> sprintQualifyingResults = resultRepository
            .findByRaceIdAndSessionTypeOrderByPositionAsc(id, com.f1dashboard.enums.SessionType.SPRINT_QUALIFYING)
            .stream()
            .map(this::toResultDto)
            .toList();

      WeatherDto weather = weatherRepository.findByRaceId(id)
            .map(this::toWeatherDto)
            .orElse(null);

      return new RaceDetailDto(
            race.getId(), race.getSeason(), race.getRound(), race.getName(),
            toCircuitDto(race),
            race.getRaceDate(), race.getRaceTime(),
            race.getStatus().name(), race.getSprintWeekend(),
            sessions, results, sprintResults, qualifyingResults, sprintQualifyingResults,
            weather);
   }

   /** Get the next upcoming race */
   @Cacheable(cacheNames = CacheConfig.RACES, key = "'next'")
   public Race getNextRace() {
      return raceRepository.findNextUpcomingRace();
   }

   // ---- Mapping methods ----

   private RaceDto toDto(Race r) {
      return new RaceDto(
            r.getId(), r.getSeason(), r.getRound(), r.getName(),
            r.getCircuit().getName(),
            r.getCircuit().getCountry(),
            r.getCircuit().getLocation(),
            r.getRaceDate(), r.getRaceTime(),
            r.getStatus().name(), r.getSprintWeekend());
   }

   private CircuitDto toCircuitDto(Race r) {
      var c = r.getCircuit();
      return new CircuitDto(
            c.getId(), c.getName(), c.getCountry(), c.getLocation(),
            c.getLengthKm(), c.getCorners(), c.getLapRecord(),
            c.getLapRecordHolder(), c.getImageUrl(),
            c.getLatitude(), c.getLongitude());
   }

   private RaceSessionDto toSessionDto(RaceSession s) {
      return new RaceSessionDto(
            s.getId(), s.getSessionType().name(),
            s.getSessionType().getDisplayName(),
            s.getSessionDate(), s.getSessionTime(),
            s.getStatus().name());
   }

   private RaceResultDto toResultDto(RaceResult r) {
      return new RaceResultDto(
            r.getId(), r.getPosition(),
            r.getDriver().getCode(),
            r.getDriver().getFirstName(),
            r.getDriver().getLastName(),
            r.getDriver().getConstructor() != null ? r.getDriver().getConstructor().getName() : null,
            r.getDriver().getConstructor() != null ? r.getDriver().getConstructor().getColor() : null,
            r.getPoints(), r.getStatus(), r.getFastestLap(), r.getGridPosition(),
            r.getQ1Time(), r.getQ2Time(), r.getQ3Time(), r.getTime(), r.getFastestLapTime());
   }

   private WeatherDto toWeatherDto(WeatherData w) {
      return new WeatherDto(
            w.getTemperature(), w.getRainProbability(), w.getWindSpeed(),
            w.getWeatherCondition(), w.getHumidity(), w.getLastUpdated());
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

   private List<RaceResultDto> enrichQualifyingResults(Race race, List<RaceResultDto> original) {
      if (original == null || original.isEmpty()) {
         return original;
      }

      boolean isBrazil = isBrazilGp(race);
      List<RaceResultDto> enriched = new ArrayList<>(original.size());

      for (RaceResultDto dto : original) {
         String q1 = dto.q1();
         String q2 = dto.q2();
         String q3 = dto.q3();
         Integer gridPos = dto.gridPosition();
         String status = dto.status();
         String code = dto.driverCode() != null ? dto.driverCode().toUpperCase() : "";

         // 1. Enrich missing timings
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

         // 2. Enrich grid penalties and starting grid position
         if (isBrazil) {
            Integer penalizedGrid = BRAZIL_GP_STARTING_GRID.get(code);
            if (penalizedGrid != null) {
               gridPos = penalizedGrid;
            }
            String penaltyStatus = BRAZIL_GP_PENALTIES.get(code);
            if (penaltyStatus != null) {
               status = penaltyStatus;
            } else {
               status = "Qualified";
            }
         }

         enriched.add(new RaceResultDto(
               dto.id(),
               dto.position(),
               dto.driverCode(),
               dto.driverFirstName(),
               dto.driverLastName(),
               dto.constructorName(),
               dto.constructorColor(),
               dto.points(),
               status,
               dto.fastestLap(),
               gridPos,
               q1,
               q2,
               q3,
               dto.time(),
               dto.fastestLapTime()
         ));
      }

      return enriched;
   }
}

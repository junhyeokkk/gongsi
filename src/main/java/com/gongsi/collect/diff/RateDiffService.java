package com.gongsi.collect.diff;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gongsi.collect.diff.ChangeEventPublisher.Event;
import com.gongsi.collect.diff.ProductIdRepository.Ids;
import com.gongsi.collect.fetch.RawSnapshotRepository;
import com.gongsi.collect.fetch.RawSnapshotRepository.RawPage;
import com.gongsi.collect.normalize.NormalizeService;
import com.gongsi.collect.normalize.parse.CreditNormalizer;
import com.gongsi.collect.normalize.parse.Normalizer;
import com.gongsi.collect.normalize.parse.RecordParser;
import com.gongsi.common.GongsiException;
import com.gongsi.common.ProductType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

// DiffStep 이 호출 - targetDate 원문을 권역별 직전 수집일 원문과 비교해 이력·change_event 적재 (ADR-0003)
@Service
public class RateDiffService {

    private static final Logger log = LoggerFactory.getLogger(RateDiffService.class);

    // 권역 상품의 20% 넘게(최소 5개) 하루에 사라지거나 생기면 급변 (실측: 정상 최대 7/59, 누락 10/20)
    private static final int MASS_CHANGE_MIN = 5;
    private static final double MASS_CHANGE_RATIO = 0.2;

    private final RawSnapshotRepository rawRepo;
    private final RawRateReader reader;
    private final DiffHoldRepository holdRepo;
    private final ProductIdRepository idRepo;
    private final RateHistoryRepository historyRepo;
    private final ChangeEventPublisher publisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate tx;

    public RateDiffService(RawSnapshotRepository rawRepo, RawRateReader reader, DiffHoldRepository holdRepo,
                           ProductIdRepository idRepo, RateHistoryRepository historyRepo,
                           ChangeEventPublisher publisher, ObjectMapper objectMapper, TransactionTemplate tx) {
        this.rawRepo = rawRepo;
        this.reader = reader;
        this.holdRepo = holdRepo;
        this.idRepo = idRepo;
        this.historyRepo = historyRepo;
        this.publisher = publisher;
        this.objectMapper = objectMapper;
        this.tx = tx;
    }

    // 전 상품군을 한 트랜잭션으로 적재 (급변 권역이 있으면 나머지를 커밋한 뒤 실패로 알린다)
    public List<DiffSummary> detectChanges(LocalDate targetDate) {
        List<DiffSummary> summaries = tx.execute(status ->
                NormalizeService.TYPES.stream().map(type -> detect(type, targetDate)).toList());
        List<DiffHold> holds = summaries.stream().flatMap(s -> s.holds().stream()).toList();
        if (!holds.isEmpty()) {
            throw new MassChangeException("상품 급변 - 원문 누락 의심으로 보류 targetDate=%s %s".formatted(targetDate,
                    holds.stream().map(DiffHold::describe).collect(Collectors.joining(", "))));
        }
        return summaries;
    }

    DiffSummary detect(ProductType type, LocalDate targetDate) {
        return type == ProductType.CRED
                ? detect(type, targetDate, CreditNormalizer.INSTANCE, CreditRateField.ALL, idRepo::loadCredit)
                : detect(type, targetDate, Normalizer.of(type), ProductRateField.ALL, () -> idRepo.load(type));
    }

    // 1. 권역별 비교 (급변 권역은 보류)  2. 자연키를 id 로 바꾸기  3. 이력·이벤트 적재
    private <K, B, O> DiffSummary detect(ProductType type, LocalDate targetDate, RecordParser<K, B, O> parser,
                                         List<? extends RateField<O>> fields, Supplier<Ids<K>> idLoader) {
        Compared<K> compared = compareGroups(type, targetDate, parser, fields);
        Ids<K> ids = idLoader.get();
        Unresolved unresolved = new Unresolved();
        List<RateHistoryRepository.Row> rows = toRows(compared.changes(), ids, unresolved);
        List<Event> events = toEvents(compared.events(), ids, unresolved);
        ProductFamily family = ProductFamily.of(type);
        int rateInserted = historyRepo.insertAll(family, targetDate, rows);
        int eventInserted = publisher.publish(family, targetDate, events);

        Map<ChangeEventType, Long> detected = compared.events().stream()
                .collect(Collectors.groupingBy(DetectedEvent::type, TreeMap::new, Collectors.counting()));
        log.info("diff {} targetDate={} rateChanges={} events={} inserted={}/{} unresolved={} holds={}",
                type, targetDate, compared.changes().size(), detected,
                rateInserted, eventInserted, unresolved.count, compared.holds());
        return new DiffSummary(type, detected, rateInserted, eventInserted, unresolved.count, compared.holds());
    }

    // 권역마다 직전 수집일 원문과 비교 (직전 원문이 없는 권역은 첫 수집이라 건너뛴다)
    private <K, B, O> Compared<K> compareGroups(ProductType type, LocalDate targetDate, RecordParser<K, B, O> parser,
                                                List<? extends RateField<O>> fields) {
        Map<String, List<RawPage>> today = byGroup(rawRepo.findByDate(targetDate, type));
        if (today.isEmpty()) {
            throw new GongsiException("raw_snapshot 없음 fetchedOn=%s type=%s".formatted(targetDate, type));
        }
        Map<String, LocalDate> prevDates = rawRepo.latestDatesBefore(type, targetDate);
        Map<LocalDate, Map<String, List<RawPage>>> prevPages = new HashMap<>(); // 날짜별 한 번만 조회
        Set<String> accepted = holdRepo.acceptedGroups(type, targetDate);
        Compared<K> compared = new Compared<>(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        today.forEach((group, pages) -> {
            LocalDate prevDate = prevDates.get(group);
            if (prevDate == null) {
                log.info("diff {} targetDate={} group={} 첫 수집 - 기준선", type, targetDate, group);
                return;
            }
            RawRates<K, O> prev = reader.read(parser,
                    prevPages.computeIfAbsent(prevDate, d -> byGroup(rawRepo.findByDate(d, type))).get(group));
            RawRates<K, O> now = reader.read(parser, pages);
            DiffResult<K> result = RateDiffCalculator.compare(prev.products(), now.products(), now.quarantined(), fields);
            DiffHold change = new DiffHold(targetDate, type, group,
                    productEvents(result, ChangeEventType.CLOSED), productEvents(result, ChangeEventType.NEW),
                    prev.products().size(), now.products().size());
            if (isMassChange(change) && !accepted.contains(group)) {
                holdRepo.hold(change);
                compared.holds().add(change);
                return;
            }
            holdRepo.release(type, targetDate, group);
            compared.changes().addAll(result.rateChanges());
            compared.events().addAll(result.events());
        });
        return compared;
    }

    private static Map<String, List<RawPage>> byGroup(List<RawPage> pages) {
        return pages.stream().collect(Collectors.groupingBy(RawPage::finGrpNo, TreeMap::new, Collectors.toList()));
    }

    // 한 권역 상품이 한꺼번에 사라지거나 생겼는지 - 원문을 일부만 받은 것으로 의심
    static boolean isMassChange(DiffHold c) {
        return exceeds(c.closed(), c.prevProducts()) || exceeds(c.added(), c.todayProducts());
    }

    private static int productEvents(DiffResult<?> result, ChangeEventType type) {
        return (int) result.events().stream().filter(e -> e.optionKey() == null && e.type() == type).count();
    }

    private static boolean exceeds(int changed, int total) {
        return changed > Math.max(MASS_CHANGE_MIN, total * MASS_CHANGE_RATIO);
    }

    private static <K> List<RateHistoryRepository.Row> toRows(List<RateChange<K>> changes, Ids<K> ids,
                                                              Unresolved unresolved) {
        List<RateHistoryRepository.Row> rows = new ArrayList<>();
        for (RateChange<K> c : changes) {
            Long optionId = ids.option(c.product(), c.optionKey());
            if (optionId == null) {
                unresolved.add(c.product() + "|" + c.optionKey());
                continue;
            }
            rows.add(new RateHistoryRepository.Row(optionId, c.field().column(), c.oldValue(), c.newValue()));
        }
        return rows;
    }

    private <K> List<Event> toEvents(List<DetectedEvent<K>> detected, Ids<K> ids, Unresolved unresolved) {
        List<Event> events = new ArrayList<>();
        for (DetectedEvent<K> e : detected) {
            Long productId = ids.product(e.product());
            Long optionId = e.optionKey() == null ? null : ids.option(e.product(), e.optionKey());
            if (productId == null || (e.optionKey() != null && optionId == null)) {
                unresolved.add(e.product() + "|" + e.optionKey());
                continue;
            }
            events.add(new Event(productId, optionId, e.type(), payload(e.changes())));
        }
        return events;
    }

    // RATE_UP/DOWN 은 바뀐 필드와 전후 값, 나머지는 null
    private String payload(List<? extends RateChange<?>> changes) {
        if (changes.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> fields = changes.stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("field", c.field().column());
            m.put("old", c.oldValue());
            m.put("new", c.newValue());
            return m;
        }).toList();
        try {
            return objectMapper.writeValueAsString(Map.of("changes", fields));
        } catch (JsonProcessingException e) {
            throw new GongsiException("change_event payload 직렬화 실패", e);
        }
    }

    // 권역별 비교를 모은 상품군 결과 - 금리 변동, 이벤트, 보류한 권역
    private record Compared<K>(List<RateChange<K>> changes, List<DetectedEvent<K>> events, List<DiffHold> holds) {
    }

    // normalize 를 거치지 않은 날짜의 상품·옵션은 id 가 없다 - 버리고 수만 센다
    private static final class Unresolved {
        private int count;

        void add(String ref) {
            if (count++ < 5) {
                log.warn("diff id 없음 {}", ref);
            }
        }
    }
}

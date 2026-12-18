package toktrak.tests;

import static org.junit.jupiter.api.Assertions.*;
import static toktrak.store.EventTypes.FX_RATE_UPDATED;
import static toktrak.store.EventTypes.IDENTITY_USER_AUTHENTICATED;
import static toktrak.store.EventTypes.USAGE_UPLOADED;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import toktrak.http.DashboardCurrency;
import toktrak.http.Pages;
import toktrak.http.UsageRange;
import toktrak.projection.Projection;
import toktrak.store.EventEnvelope;

/// Page-level decisions that every dashboard request passes through, checked straight on the
/// projection so mutation testing reaches them without rendering or serving a page.
final class PagesTest {
  private static final Instant AT = Instant.parse("2026-07-15T00:00:00Z");
  private static final LocalDate TODAY = LocalDate.parse("2026-07-15");
  private static final String ISSUER = "https://issuer.example";
  private static final String SUBJECT = "user-1";

  /// The factories assert that EUR pages have a rate, so a missing fallback is a failed page.
  @Test
  void given_noExchangeRate_when_resolvingEffectiveCurrency_then_eurFallsBackToUsd() {
    var projection = Projection.empty();

    assertEquals(DashboardCurrency.USD, Pages.effectiveCurrency(projection, DashboardCurrency.EUR));
    assertEquals(DashboardCurrency.USD, Pages.effectiveCurrency(projection, DashboardCurrency.USD));
  }

  @Test
  void given_exchangeRate_when_resolvingEffectiveCurrency_then_keepsRequestedCurrency() {
    var projection = Projection.empty();
    projection.apply(
        EventEnvelope.create(
            FX_RATE_UPDATED, AT, "system", Map.of("date", "2026-07-14", "eurPerUsd", "0.92")));

    assertEquals(DashboardCurrency.EUR, Pages.effectiveCurrency(projection, DashboardCurrency.EUR));
    assertEquals(DashboardCurrency.USD, Pages.effectiveCurrency(projection, DashboardCurrency.USD));
  }

  @Test
  void given_noUsage_when_resolvingVisualizationsRange_then_selectsCurrentMonthAndToday() {
    var projection = Projection.empty();

    UsageRange month = Pages.visualizationsRange(projection, Map.of(), TODAY);
    UsageRange all = Pages.visualizationsRange(projection, Map.of("range", "all"), TODAY);

    assertEquals(
        new UsageRange(UsageRange.Kind.MONTH, date("2026-07-01"), date("2026-07-31")), month);
    assertEquals(new UsageRange(UsageRange.Kind.ALL, TODAY, TODAY), all);
    assertEquals("/visualizations?range=month&month=2026-07&", Pages.visualizationsPath(month));
    assertEquals("/visualizations?range=all&", Pages.visualizationsPath(all));
  }

  @Test
  void given_futureDatedUsage_when_resolvingVisualizationsRange_then_ignoresDatesAfterToday() {
    var projection = projectionWithUsage("2026-05-10", "2026-08-01");

    UsageRange month = Pages.visualizationsRange(projection, Map.of(), TODAY);
    UsageRange all = Pages.visualizationsRange(projection, Map.of("range", "all"), TODAY);

    assertEquals(
        new UsageRange(UsageRange.Kind.MONTH, date("2026-05-01"), date("2026-05-31")), month);
    assertEquals(new UsageRange(UsageRange.Kind.ALL, date("2026-05-10"), date("2026-05-10")), all);
  }

  /// Usage only in the future leaves an earliest date after the latest one; the range stays valid.
  @Test
  void given_onlyFutureDatedUsage_when_resolvingVisualizationsRange_then_collapsesToToday() {
    var projection = projectionWithUsage("2026-08-01");

    UsageRange month = Pages.visualizationsRange(projection, Map.of(), TODAY);
    UsageRange all = Pages.visualizationsRange(projection, Map.of("range", "all"), TODAY);

    assertEquals(
        new UsageRange(UsageRange.Kind.MONTH, date("2026-07-01"), date("2026-07-31")), month);
    assertEquals(new UsageRange(UsageRange.Kind.ALL, TODAY, TODAY), all);
  }

  @Test
  void given_explicitRangeQuery_when_resolvingVisualizationsRange_then_usageDatesDoNotApply() {
    var projection = projectionWithUsage("2026-05-10", "2026-08-01");

    UsageRange year =
        Pages.visualizationsRange(projection, Map.of("range", "year", "year", "2024"), TODAY);
    UsageRange custom =
        Pages.visualizationsRange(
            projection, Map.of("range", "custom", "from", "2026-07-20", "to", "2026-07-21"), TODAY);

    assertEquals(
        new UsageRange(UsageRange.Kind.YEAR, date("2024-01-01"), date("2024-12-31")), year);
    assertEquals(
        new UsageRange(UsageRange.Kind.CUSTOM, date("2026-07-20"), date("2026-07-21")), custom);
    assertEquals("/visualizations?range=year&year=2024&", Pages.visualizationsPath(year));
    assertEquals(
        "/visualizations?range=custom&from=2026-07-20&to=2026-07-21&",
        Pages.visualizationsPath(custom));
  }

  private static Projection projectionWithUsage(String... dates) {
    var projection = Projection.empty();
    projection.apply(
        EventEnvelope.create(
            IDENTITY_USER_AUTHENTICATED,
            AT.minusSeconds(10),
            SUBJECT,
            Map.of(
                "issuer", ISSUER,
                "subject", SUBJECT,
                "email", "user@example.com",
                "displayName", "Example User",
                "color", "#a8dadc")));
    List<Map<String, Object>> rows = java.util.Arrays.stream(dates).map(PagesTest::daily).toList();
    projection.apply(
        EventEnvelope.create(
            USAGE_UPLOADED,
            AT,
            SUBJECT,
            Map.of(
                "issuer",
                ISSUER,
                "subject",
                SUBJECT,
                "upload",
                Map.of(
                    "trackerVersion",
                    "1",
                    "ccusageVersion",
                    "20.0.17",
                    "clientTimeZone",
                    "UTC",
                    "full",
                    true,
                    "generatedAt",
                    AT.minusSeconds(1).toString(),
                    "reports",
                    Map.of("daily", Map.of("ok", true, "json", Map.of("daily", rows)))))));
    return projection;
  }

  private static Map<String, Object> daily(String period) {
    return Map.of(
        "period", period,
        "agent", "claude",
        "inputTokens", 10,
        "outputTokens", 0,
        "cacheCreationTokens", 0,
        "cacheReadTokens", 0,
        "totalTokens", 10,
        "totalCost", 1);
  }

  private static LocalDate date(String value) {
    return LocalDate.parse(value);
  }
}

package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.MockClock;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

class HttpMeasurementsTests {
    private final MockClock clock = new MockClock();
    private final HttpMeasurements metrics = new HttpMeasurements(clock);
    private final HttpMeasurementFilter filter = new HttpMeasurementFilter(metrics);

    @Test
    void inclusiveNativeBucketsKeepTheirCountsDuringAnIdleDay() {
        for (long threshold : List.of(200_000_000L, 300_000_000L, 500_000_000L)) {
            for (int adjustment = -1; adjustment <= 1; adjustment++) {
                metrics.record(HttpMeasurements.Route.DETAIL, HttpMeasurements.Outcome.SUCCESS, threshold + adjustment);
            }
        }
        clock.add(Duration.ofDays(1));
        var s = metrics.snapshot().getFirst();
        assertThat(s.count()).isEqualTo(9);
        assertThat(s.totalNanos()).isEqualTo(3_000_000_000L);
        assertThat(s.le200()).isEqualTo(2);
        assertThat(s.le300()).isEqualTo(5);
        assertThat(s.le500()).isEqualTo(8);
        assertThat(s.overflow()).isOne();
    }

    @Test
    void arbitraryInputAndReusedThreadsDoNotAddDimensions() throws Exception {
        for (int i = 0; i < 2000; i++) {
            var value = UUID.randomUUID().toString();
            var request = new MockHttpServletRequest("CUSTOM" + i, "/api/v1/" + value);
            request.setQueryString("q=" + value);
            request.addHeader(CorrelationIdFilter.HEADER, value);
            request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, value);
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) ->
                    ((MockHttpServletResponse) res).setStatus(401));
        }
        var series = metrics.snapshot();
        assertThat(series).hasSize(1);
        assertThat(series.getFirst().route()).isEqualTo(HttpMeasurements.Route.UNMAPPED);
        assertThat(series.getFirst().outcome()).isEqualTo(HttpMeasurements.Outcome.DENIED);
        assertThat(series.getFirst().count()).isEqualTo(2000);
    }

    @Test
    void oneTranslatedResponseOrOneEscapingExceptionEvenOnTheSameThread() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/listings/" + UUID.randomUUID());
        var method = java.util.Arrays.stream(ListingController.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("detail")).findFirst().orElseThrow();
        var handler = new HandlerMethod(mock(ListingController.class), method);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            req.setAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE, handler);
            response.setStatus(503);
        });
        var failure = new ServletException("test");
        var next = new MockHttpServletRequest();
        var thrown = catchThrowable(() -> filter.doFilter(next, new MockHttpServletResponse(),
                (req, res) -> { throw failure; }));
        assertThat(thrown).isSameAs(failure);
        assertThat(metrics.snapshot()).extracting(s -> s.route() + "/" + s.outcome() + "/" + s.count())
                .containsExactlyInAnyOrder("DETAIL/UNAVAILABLE/1", "UNMAPPED/THROWN/1");
    }

    @Test
    void aBrokenCollectorCannotChangeSuccessOrMaskTheOriginalFailure() throws Exception {
        var broken = mock(HttpMeasurements.class);
        doThrow(new IllegalStateException("measurement failed")).when(broken).record(any(), any(), anyLong());
        var isolated = new HttpMeasurementFilter(broken);
        var response = new MockHttpServletResponse();
        isolated.doFilter(new MockHttpServletRequest(), response, (req, res) -> {
            assertThat(res).isSameAs(response);
            response.setStatus(201);
            response.setHeader(CorrelationIdFilter.HEADER, "unchanged");
            response.getWriter().print("created");
        });
        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo("unchanged");
        assertThat(response.getContentAsString()).isEqualTo("created");
        var failure = new ServletException("original");
        assertThat(catchThrowable(() -> isolated.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(),
                (req, res) -> { throw failure; }))).isSameAs(failure);
    }

    @Test
    void classifyResponsesWithoutCountingTheirErrorDispatchAgain() throws Exception {
        for (int code : List.of(204, 302, 400, 401, 403, 404, 405, 409, 422, 429, 500, 503)) {
            var request = new MockHttpServletRequest();
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> response.setStatus(code));
            request.setDispatcherType(DispatcherType.ERROR);
            request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/error");
            filter.doFilter(request, response, (req, res) -> response.setStatus(500));
        }
        assertThat(metrics.snapshot()).extracting(s -> s.outcome() + "/" + s.count())
                .containsExactlyInAnyOrder("SUCCESS/1", "OTHER/1", "VALIDATION/2", "DENIED/2",
                        "NOT_FOUND/1", "CLIENT_ERROR/1", "CONFLICT/1", "THROTTLED/1",
                        "SERVER_ERROR/1", "UNAVAILABLE/1");
    }

    @Test
    void snapshotsRemainConsistentDuringConcurrentRecording() throws Exception {
        try (var pool = Executors.newFixedThreadPool(5)) {
            var writes = java.util.stream.IntStream.range(0, 4).mapToObj(worker -> pool.submit(() -> {
                for (int i = 0; i < 5000; i++) {
                    metrics.record(HttpMeasurements.Route.SEARCH, HttpMeasurements.Outcome.SUCCESS, 1000);
                }
            })).toList();
            for (int i = 0; i < 300; i++) {
                for (var s : metrics.snapshot()) {
                    assertThat(s.le200()).isEqualTo(s.count());
                    assertThat(s.overflow()).isZero();
                }
            }
            for (var write : writes) write.get();
        }
        assertThat(metrics.snapshot().getFirst().count()).isEqualTo(20_000);
    }
}

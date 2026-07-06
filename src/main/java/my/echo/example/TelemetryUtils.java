package my.echo.example;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.BaggageBuilder;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

import java.util.Map;

public class TelemetryUtils {

    // Инициализируем Tracer для создания новых спанов (имя можно поменять на имя твоего сервира)
    private static final Tracer TRACER = GlobalOpenTelemetry.getTracer("application-tracer");

    // 1. Получаем Meter для нашего приложения
    private static final Meter METER =
            GlobalOpenTelemetry.getMeter("application-meter");

    // 2. Создаем инструменты (они создаются один раз при старте приложения!)
    private static final LongCounter METHOD_CALLS = METER
            .counterBuilder("business.method.calls")
            .setDescription("Счетчик вызовов бизнес-методов")
            .build();

    private static final DoubleHistogram EXECUTION_TIME = METER
            .histogramBuilder("business.method.time")
            .setDescription("Время выполнения бизнес-методов в миллисекундах")
            .setUnit("ms")
            .build();


    // ========================================================================
    // 1. ОБОГАЩЕНИЕ КОНТЕКСТА (Baggage + Span Attributes)
    // ========================================================================

    public static void withAttributes(Map<String, String> attributes, ThrowingRunnable action) {
        if (attributes == null || attributes.isEmpty()) {
            try {
                action.run();
            } catch (Exception e) {
                throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
            }
            return;
        }

        BaggageBuilder baggageBuilder = Baggage.fromContext(Context.current()).toBuilder();

        // Безопасное добавление: игнорируем null значения, чтобы OTel не выбросил ошибку
        attributes.forEach((k, v) -> {
            if (k != null && v != null) baggageBuilder.put(k, v);
        });

        try (Scope scope = baggageBuilder.build().makeCurrent()) {
            Span currentSpan = Span.current();
            attributes.forEach((k, v) -> {
                if (k != null && v != null) currentSpan.setAttribute(k, v);
            });

            action.run();
        } catch (Exception e) {
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    public static <T> T withAttributes(Map<String, String> attributes, ThrowingSupplier<T> action) {
        if (attributes == null || attributes.isEmpty()) {
            try {
                return action.get();
            } catch (Exception e) {
                throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
            }
        }

        BaggageBuilder baggageBuilder = Baggage.fromContext(Context.current()).toBuilder();
        attributes.forEach((k, v) -> {
            if (k != null && v != null) baggageBuilder.put(k, v);
        });

        try (Scope scope = baggageBuilder.build().makeCurrent()) {
            Span currentSpan = Span.current();
            attributes.forEach((k, v) -> {
                if (k != null && v != null) currentSpan.setAttribute(k, v);
            });

            return action.get();
        } catch (Exception e) {
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    // Безопасные перегрузки для одиночных параметров
    public static void withAttributes(String key, String value, ThrowingRunnable action) {
        if (key == null || value == null) {
            try {
                action.run(); // Если данных нет, просто выполняем код без телеметрии
            } catch (Exception e) {
                throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
            }
            return;
        }
        withAttributes(Map.of(key, value), action);
    }

    public static <T> T withAttributes(String key, String value, ThrowingSupplier<T> action) {

        if (key == null || value == null) {
            try {
                return action.get();
            } catch (Exception e) {
                throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
            }
        }
        return withAttributes(Map.of(key, value), action);
    }

    // ========================================================================
    // 2. СОЗДАНИЕ НОВЫХ СПАНОВ (Изоляция операций)
    // ========================================================================

    public static void inSpan(String spanName, ThrowingRunnable action) {
        Span span = TRACER.spanBuilder(spanName).startSpan();

        long startTime = System.nanoTime();

        Attributes metricAttrs = Attributes.of(AttributeKey.stringKey("method_name"), spanName);
        try (Scope scope = span.makeCurrent()) {
            action.run();

            // 3. УСПЕХ: Увеличиваем счетчик вызовов с тегом status=success
            METHOD_CALLS.add(1, metricAttrs.toBuilder()
                    .put("status", "success")
                    .build()
            );

            span.setStatus(StatusCode.OK);
        } catch (Exception e) {
            span.recordException(e);
            span.setStatus(StatusCode.ERROR, e.getMessage());

            // 3. ОШИБКА: Увеличиваем счетчик с тегом status=error
            METHOD_CALLS.add(1, metricAttrs.toBuilder()
                    .put("status", "error")
                    .put("exception_type", e.getClass().getSimpleName()).build());

            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        } finally {
            long durationNs = System.nanoTime() - startTime;
            EXECUTION_TIME.record(durationNs / 1_000_000.0, metricAttrs);

            span.end();
        }
    }

    public static <T> T inSpan(String spanName, ThrowingSupplier<T> action) {
        Span span = TRACER.spanBuilder(spanName).startSpan();

        long startTime = System.nanoTime();

        Attributes metricAttrs = Attributes.of(AttributeKey.stringKey("method_name"), spanName);

        try (Scope scope = span.makeCurrent()) {
            T result = action.get();
            span.setStatus(StatusCode.OK);

            // 3. УСПЕХ: Увеличиваем счетчик вызовов с тегом status=success
            METHOD_CALLS.add(1, metricAttrs.toBuilder()
                    .put("status", "success").build());

            return result;
        } catch (Exception e) {
            span.recordException(e);
            span.setStatus(StatusCode.ERROR, e.getMessage());

            // 3. ОШИБКА: Увеличиваем счетчик с тегом status=error
            METHOD_CALLS.add(1, metricAttrs.toBuilder()
                    .put("status", "error")
                    .put("exception_type", e.getClass().getSimpleName()).build());


            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        } finally {

            long durationNs = System.nanoTime() - startTime;
            EXECUTION_TIME.record(durationNs / 1_000_000.0, metricAttrs);

            span.end();
        }
    }
}


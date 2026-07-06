package my.echo.example;

import com.example.echo.Api;
import com.example.echo.EchoServiceGrpc;
import com.example.echo.ModifierServiceGrpc;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.StreamObserver;
import io.helidon.common.tls.Tls;
import io.helidon.common.uri.UriInfo;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.HeaderNames;
import io.helidon.logging.common.HelidonMdc;
import io.helidon.logging.common.LogConfig;
import io.helidon.service.registry.Services;
import io.helidon.telemetry.otelconfig.HelidonOpenTelemetry;
import io.helidon.tracing.Tracer;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.grpc.ClientUriSuppliers;
import io.helidon.webclient.grpc.GrpcClient;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.grpc.GrpcRouting;
import io.helidon.webserver.observe.ObserveFeature;
import io.helidon.webserver.observe.tracing.TracingObserver;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.exporter.otlp.logs.OtlpGrpcLogRecordExporter;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;
import io.opentelemetry.instrumentation.runtimemetrics.java17.RuntimeMetrics;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.LogRecordProcessor;
import io.opentelemetry.sdk.logs.ReadWriteLogRecord;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

import java.time.Duration;
import java.util.Map;

public class AppBootstrap {

    private static final Logger logger = LoggerFactory.getLogger(AppBootstrap.class);

    public static void main(String[] args) {
//        System.setProperty("io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender.debug", "true");
        LogConfig.configureRuntime();

        SLF4JBridgeHandler.removeHandlersForRootLogger();
        SLF4JBridgeHandler.install();

        Config config = Config.builder()
                .sources(
                        ConfigSources.environmentVariables(),
                        ConfigSources.systemProperties(),
                        ConfigSources.classpath("application.yaml").optional()
                )
                .build();

        int port = config.get("server.port").asInt().orElse(8080);

        String serviceName = config.get("otel.service.name").asString().orElse("echo-service-helidon");
        String tracingUrl = config.get("otel.exporter.otlp.traces.endpoint").asString().orElse("http://localhost:4317");
        String metricsUrl = config.get("otel.exporter.otlp.metrics.endpoint").asString().orElse("http://localhost:4317");
        String logsUrl = config.get("otel.exporter.otlp.logs.endpoint").asString().orElse("http://localhost:4317");

        Resource resource = Resource.getDefault().toBuilder()
                .put("service.name", serviceName)
                .build();

        // ТРЕЙСЫ
        OtlpGrpcSpanExporter spanExporter = OtlpGrpcSpanExporter.builder()
                .setEndpoint(tracingUrl)
                .build();

        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(BatchSpanProcessor.builder(spanExporter).build())
                .setResource(resource)
                .build();

        // МЕТРИКИ
        OtlpGrpcMetricExporter metricExporter = OtlpGrpcMetricExporter.builder()
                .setEndpoint(metricsUrl)
                .build();

//        LoggingMetricExporter loggingMetricExporter = LoggingMetricExporter.create();

        SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .registerMetricReader(PeriodicMetricReader.builder(metricExporter).setInterval(Duration.ofSeconds(5)).build())
//                .registerMetricReader(PeriodicMetricReader.builder(loggingMetricExporter).setInterval(Duration.ofSeconds(20)).build())
                .setResource(resource)
                .build();

        // ЛОГИ
        OtlpGrpcLogRecordExporter logExporter = OtlpGrpcLogRecordExporter.builder()
                .setEndpoint(logsUrl)
                .build();

        SdkLoggerProvider loggerProvider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(BatchLogRecordProcessor.builder(logExporter).build())
//                .addLogRecordProcessor(new OperationIdLogProcessor())
                .addLogRecordProcessor(new BaggageToLogProcessor())
                .setResource(resource)
                .build();

        ContextPropagators propagators = ContextPropagators.create(
                TextMapPropagator.composite(
                        W3CTraceContextPropagator.getInstance(),
                        W3CBaggagePropagator.getInstance()
                )
        );

        // Финальная сборка глобального объекта OpenTelemetry
        OpenTelemetrySdk openTelemetry = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .setMeterProvider(meterProvider)
                .setLoggerProvider(loggerProvider)
                .setPropagators(propagators)
                .build();

//        @SuppressWarnings("resource")
        RuntimeMetrics runtimeMetrics = RuntimeMetrics.create(openTelemetry);

        // 2. Регистрируем хук выключения (Shutdown Hook)
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Останавливаем сбор JVM метрик...");
            openTelemetry.close();
            runtimeMetrics.close();
            System.out.println("✅ Телеметрия успешно сброшена в сеть. Выключаемся.");
        }));

        HelidonOpenTelemetry.global(openTelemetry, serviceName, Map.of());

        io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender.install(openTelemetry);

        String extraWord = config.get("app.extra-word").asString().orElse("Helidon");

        logger.info("after init ");

        GrpcClient grpcClient = GrpcClient.builder()
                .tls(Tls.builder().enabled(false).build())
                .baseUri("http://placeholder-uri")
                .clientUriSupplier(ClientUriSuppliers.RoundRobinSupplier.create(ClientUri.create(UriInfo.builder()
                                        .port(port)
                                        .host("localhost")
                                        .scheme("http")
                                        .build()
                                )
                        )
                )
                .build();
        GrpcTelemetry grpcTelemetry = GrpcTelemetry.create(openTelemetry);
        var modifierStub = ModifierServiceGrpc.newBlockingStub(grpcClient.channel(grpcTelemetry.newClientInterceptor()));

        // 2. Оборачиваем твою реализацию сервиса в перехватчик
        ServerServiceDefinition modifierService = ServerInterceptors.intercept(
                new ModifierServiceImpl(extraWord),
                grpcTelemetry.newServerInterceptor()
        );

        ServerServiceDefinition echoService = ServerInterceptors.intercept(
                new EchoServiceImpl(modifierStub),
                grpcTelemetry.newServerInterceptor()
        );

        // 6. Роутинг gRPC
        var grpcRouting = GrpcRouting.builder()
                .service(modifierService)
                .service(echoService);


        // Собираем ObserveFeature строго вручную
        ObserveFeature observeFeature = ObserveFeature.builder()
                // Явно добавляем перехватчик трейсов (он будет спанить HTTP/gRPC запросы)
                .addObserver(TracingObserver.create(Services.get(Tracer.class)))
                // Явно добавляем перехватчик метрик (создаст эндпоинт /observe/metrics)
//                .addObserver(MetricsObserver.builder().build())
//                .addObserver(LogObserver.create())
                .build();

        WebServer.builder()
                .addRouting(grpcRouting)
                .addFeature(observeFeature)
                .port(port)
                .routing(http -> http
                                .addFilter((chain, req, res) -> {
                                    // 1. Достаем сквозной ID из банковского заголовка (например, "Operation-Id")
                                    String operationId = req.headers()
                                            .first(HeaderNames.create("Operation-Id")) // Ищем заголовок
                                            .orElse("UNKNOWN-OP-ID");

                                    // 2. Кладем его в MDC для консольных логов
                                    HelidonMdc.set("operation_id", operationId);

                                    try {
                                        // 4. ПЕРЕДАЕМ УПРАВЛЕНИЕ ДАЛЬШЕ (тот самый аналог req.next())
                                        TelemetryUtils.withAttributes("bank.operation_id", operationId, chain::proceed);
                                    } finally {
                                        // 5. Обязательно очищаем контекст!
                                        HelidonMdc.remove("operation_id");
                                    }
                                })
                                .get("/echo", (req, res) -> {

                                    logger.info("STARTED http");

                                    String input = req.query().first("text").orElse("default_text");

                                    // Блокирующий вызов к самому себе (gRPC) через виртуальные потоки
                                    Api.EchoResponse grpcRes = modifierStub.modify(
                                            Api.EchoRequest.newBuilder().setText(input).build()
                                    );

                                    TelemetryUtils.inSpan("sleep", () -> {
                                        Thread.sleep(1000);
                                    });

                                    TelemetryUtils.inSpan("test_fast_method", () -> {
                                        System.out.println("Работаю быстро!");
                                    });

                                    res.send(grpcRes.getText());

                                    TelemetryUtils.withAttributes("just.for.end.log", "sdasdsa", () -> logger.info("ended http"));
                                })
                )
                .build()
                .start();

        logger.info("Server started");
    }
}

// Сервис №1: Добавляет слово к строке
class ModifierServiceImpl extends ModifierServiceGrpc.ModifierServiceImplBase {
    private static final Logger LOGGER = LoggerFactory.getLogger(ModifierServiceImpl.class);

    private final String extraWord;

    public ModifierServiceImpl(String extraWord) {
        this.extraWord = extraWord;
    }

    @Override
    public void modify(Api.EchoRequest request, StreamObserver<Api.EchoResponse> responseObserver) {
        LOGGER.info("modify started");

        String resultText = request.getText() + " " + extraWord;
        Api.EchoResponse response = Api.EchoResponse.newBuilder()
                .setText(resultText)
                .build();

        TelemetryUtils.inSpan("test_fast_method_grpc", () -> {
            System.out.println("Работаю быстро!");
        });


        TelemetryUtils.inSpan("modify sleep", () -> {
            Thread.sleep(1000);
        });

        responseObserver.onNext(response);
        responseObserver.onCompleted();
        LOGGER.info("modify ended");
    }
}

// Сервис №2: Echo, который сам вызывает ModifierService
class EchoServiceImpl extends EchoServiceGrpc.EchoServiceImplBase {
    private final Logger LOGGER = LoggerFactory.getLogger(EchoServiceImpl.class);
    private final ModifierServiceGrpc.ModifierServiceBlockingStub modifierClient;

    public EchoServiceImpl(ModifierServiceGrpc.ModifierServiceBlockingStub modifierClient) {
        this.modifierClient = modifierClient;
    }

    @Override
    public void echo(Api.EchoRequest request, StreamObserver<Api.EchoResponse> responseObserver) {

        TelemetryUtils.withAttributes(Map.of("echo.grpc.tag", "asdsadsad", "bank.operation_id", "asd"), () -> {
            LOGGER.info("started echo");
            // Блокирующий gRPC вызов работает внутри текущего виртуального потока
            Api.EchoResponse modifiedResponse = modifierClient.modify(request);

            responseObserver.onNext(modifiedResponse);
            responseObserver.onCompleted();

            LOGGER.info("ended echo");
        });

    }
}

class BaggageToLogProcessor implements LogRecordProcessor {

    @Override
    public void onEmit(io.opentelemetry.context.Context context, ReadWriteLogRecord logRecord) {
        // Достаем Багаж из текущего контекста
        Baggage baggage = Baggage.fromContext(context);

        // Проходимся по всем элементам багажа и добавляем их в атрибуты лога
        baggage.forEach((key, baggageEntry) -> {
            logRecord.setAttribute(AttributeKey.stringKey(key), baggageEntry.getValue());
        });
    }
}

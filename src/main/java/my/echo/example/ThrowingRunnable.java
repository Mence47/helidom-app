package my.echo.example;

// Интерфейс для void-методов с исключениями
@FunctionalInterface
public interface ThrowingRunnable {
    void run() throws Exception;
}

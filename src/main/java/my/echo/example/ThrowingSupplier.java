package my.echo.example;

// Интерфейс для методов с возвращаемым типом и исключениями
@FunctionalInterface
public interface ThrowingSupplier<T> {
    T get() throws Exception;
}

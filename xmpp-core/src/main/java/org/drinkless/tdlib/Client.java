package org.drinkless.tdlib;

import androidx.annotation.Nullable;

import jabberx.core.CoreThread;
import jabberx.core.Session;
import jabberx.core.SyncFunctions;

/**
 * Точка обміну між інтерфейсом і ядром. Публічні методи збігаються з Client із TDLib,
 * але запити виконує {@link Session} без нативного коду.
 *
 * Усі відповіді й оновлення надходять в одному потоці ("TDLib thread") у порядку надсилання.
 */
public final class Client {
    public interface ResultHandler {
        void onResult(TdApi.Object object);
    }

    public interface ExceptionHandler {
        void onException(Throwable e);
    }

    public interface LogMessageHandler {
        void onLogMessage(int verbosityLevel, String message);
    }

    public interface Interceptor {
        /** @return відповідь на запит або null, щоб передати запит ядру */
        @Nullable TdApi.Object intercept(TdApi.Function<?> query);
    }

    public static class ExecutionException extends Exception {
        public final TdApi.Error error;

        ExecutionException(TdApi.Error error) {
            super(error.code + ": " + error.message);
            this.error = error;
        }
    }

    private final Session session;
    private final @Nullable ExceptionHandler defaultExceptionHandler;
    private volatile Interceptor interceptor;

    private Client(@Nullable ResultHandler updateHandler, @Nullable ExceptionHandler updateExceptionHandler, @Nullable ExceptionHandler defaultExceptionHandler) {
        this.defaultExceptionHandler = defaultExceptionHandler;
        this.session = new Session(update -> deliver(update, updateHandler, updateExceptionHandler));
    }

    public static Client create(ResultHandler updateHandler, ExceptionHandler updateExceptionHandler, ExceptionHandler defaultExceptionHandler) {
        Client client = new Client(updateHandler, updateExceptionHandler, defaultExceptionHandler);
        CoreThread.post(client.session::start);
        return client;
    }

    public void send(TdApi.Function<?> query, ResultHandler resultHandler, ExceptionHandler exceptionHandler) {
        Interceptor interceptor = this.interceptor;
        TdApi.Object answer = interceptor != null ? interceptor.intercept(query) : null;
        CoreThread.post(() -> {
            if (answer != null) {
                deliver(answer, resultHandler, exceptionHandler);
            } else {
                session.handle(query, result -> deliver(result, resultHandler, exceptionHandler));
            }
        });
    }

    public void send(TdApi.Function<?> query, ResultHandler resultHandler) {
        send(query, resultHandler, null);
    }

    public void setInterceptor(Interceptor interceptor) {
        this.interceptor = interceptor;
    }

    @SuppressWarnings("unchecked")
    public static <T extends TdApi.Object> T execute(TdApi.Function<T> query) throws ExecutionException {
        TdApi.Object object = SyncFunctions.execute(query);
        if (object instanceof TdApi.Error) {
            throw new ExecutionException((TdApi.Error) object);
        }
        return (T) object;
    }

    public static void setLogMessageHandler(int maxVerbosityLevel, LogMessageHandler logMessageHandler) {
        // Обробник потрібен TDLib для фатальних помилок C++; в ядрі їх немає
    }

    private void deliver(TdApi.Object object, @Nullable ResultHandler handler, @Nullable ExceptionHandler exceptionHandler) {
        if (handler == null) {
            return;
        }
        try {
            handler.onResult(object);
        } catch (Throwable cause) {
            ExceptionHandler target = exceptionHandler != null ? exceptionHandler : defaultExceptionHandler;
            if (target != null) {
                try {
                    target.onException(cause);
                } catch (Throwable ignored) { }
            }
        }
    }
}

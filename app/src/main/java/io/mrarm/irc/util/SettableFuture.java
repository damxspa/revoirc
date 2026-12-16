package io.mrarm.irc.util;

import androidx.annotation.NonNull;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class SettableFuture<V> implements Future<V> {

    private V mValue;
    private boolean mValueSet = false;

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        synchronized (this) {
            if (mValueSet)
                return false;
            mValueSet = true;
            notifyAll();
            return true;
        }
    }

    @Override
    public boolean isCancelled() {
        return false;
    }

    @Override
    public boolean isDone() {
        synchronized (this) {
            return mValueSet;
        }
    }

    @Override
    public V get() throws InterruptedException, ExecutionException {
        synchronized (this) {
            while (!mValueSet) {
                wait();
            }
            return mValue;
        }
    }

    @Override
    public V get(long timeout, @NonNull TimeUnit unit) throws InterruptedException,
            ExecutionException, TimeoutException {
        synchronized (this) {
            long remainingMs = unit.toMillis(timeout);
            long deadline = System.currentTimeMillis() + remainingMs;
            while (!mValueSet) {
                if (remainingMs <= 0)
                    throw new TimeoutException();
                wait(remainingMs);
                remainingMs = deadline - System.currentTimeMillis();
            }
            return mValue;
        }
    }

    public void set(V value) {
        synchronized (this) {
            mValue = value;
            mValueSet = true;
            notifyAll();
        }
    }

}

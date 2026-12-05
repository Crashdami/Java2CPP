package ru.nexusguard.protection.transpiler.owned;

import ru.nexusguard.protection.annotations.Native;
import ru.nexusguard.protection.annotations.ThreadOwned;
import ru.nexusguard.protection.annotations.NoStateAccess;
import java.util.Random;
import java.util.function.*;

public final class OwnedCounterCases {
    public static final class Kernel {
        public interface Action {
            int run(int x);
        }
        private static int square(int x) {
            return x * x;
        }
        @Native
        public static int increment(int x) {
            return x + 1;
        }
        @Native
        public static int nested(int x) {
            IntUnaryOperator op = y -> y + x;
            IntSupplier value = () -> op.applyAsInt(5);
            Action action = Kernel::square;
            return value.getAsInt() + action.run(7);
        }
    }

    public static final class ColdKernel {
        static {
            if (Boolean.parseBoolean("true"))
                throw new IllegalStateException("cold link");
        }
        @Native
        public static int increment(int x) {
            return x + 1;
        }
    }

    @ThreadOwned
    public static class Counter {
        private int state;
        public Counter(int start) {
            state = start;
        }
        public int increment() {
            return Kernel.increment(state++);
        }
        public int nested() {
            return Kernel.nested(state++);
        }
        public int cold() {
            return ColdKernel.increment(state++);
        }
        public int value() {
            return state;
        }
        public void replace(int value) {
            state = value;
        }
    }

    public static final class OverrideCounter extends Counter {
        public OverrideCounter(int start) {
            super(start);
        }
        @Override
        public int increment() {
            return 3 * super.increment();
        }
    }

    public static final class Sink {
        public static int calls, failAt;
        public static long checksum;
        public static void reset(int fail) {
            calls = 0;
            failAt = fail;
            checksum = 0;
        }
        @NoStateAccess
        public static void take(int x) {
            calls++;
            checksum = checksum * 1000003 + x;
            if (calls == failAt)
                throw new IllegalArgumentException("sink");
        }
    }

    public static final class Hooks {
        public static Counter counter;
    }

    public static final class InitSink {
        static {
            Hooks.counter.replace(1000);
        }
        @NoStateAccess
        public static void take(int x) {
            Sink.take(x);
        }
    }

    public static final class Loops {
        public static void array(Counter counter, int[] out) {
            int i = 0;
            do {
                out[i++] = counter.increment();
            } while (i < out.length);
        }
        public static void increment(Counter counter, int count) {
            do {
                Sink.take(counter.increment());
            } while (--count > 0);
        }
        public static void nested(Counter counter, int count) {
            do {
                Sink.take(counter.nested());
            } while (--count > 0);
        }
        public static void initializedSink(Counter counter, int count) {
            do {
                InitSink.take(counter.increment());
            } while (--count > 0);
        }
        public static void cold(Counter counter, int count) {
            do {
                Sink.take(counter.cold());
            } while (--count > 0);
        }
    }

    public static final class Negative {
        public static class Shared {
            private int state;
            public int increment() {
                return Kernel.increment(state++);
            }
        }
        @ThreadOwned
        public static class VolatileOwned {
            private volatile int state;
            public int increment() {
                return Kernel.increment(state++);
            }
        }
        @ThreadOwned
        public static class LockedOwned {
            private int state;
            public synchronized int increment() {
                return Kernel.increment(state++);
            }
        }
        public static void shared(Shared state, int n) {
            do {
                Sink.take(state.increment());
            } while (--n > 0);
        }
        public static void volatileLoop(VolatileOwned state, int n) {
            do {
                Sink.take(state.increment());
            } while (--n > 0);
        }
        public static void lockedLoop(LockedOwned state, int n) {
            do {
                Sink.take(state.increment());
            } while (--n > 0);
        }
        public static void observes(Counter state, int n) {
            do {
                Sink.take(state.increment());
                Sink.take(state.value());
            } while (--n > 0);
        }
        public static void handles(Counter state, int n) {
            try {
                do {
                    Sink.take(state.increment());
                } while (--n > 0);
            } catch (IllegalArgumentException expected) {
            }
        }
    }

    public static class LocalSub extends Counter {
        public LocalSub(int start) {
            super(start);
        }
    }

    public static final class SubLoops {
        public static void increment(LocalSub state, int count) {
            do {
                Sink.take(state.increment());
            } while (--count > 0);
        }
    }

    public static final class Probe {
        static int checks;
        static long digest;
        static void verify(int start, int count, int fail, boolean nested, boolean override) {
            Counter state = override ? new OverrideCounter(start) : new Counter(start);
            Sink.reset(fail);
            boolean threw = false;
            try {
                if (nested)
                    Loops.nested(state, count);
                else
                    Loops.increment(state, count);
            } catch (IllegalArgumentException expected) {
                threw = true;
            }
            int operations = fail > 0 && fail <= Math.max(1, count) ? fail : Math.max(1, count);
            long sum = 0;
            int x = start;
            for (int i = 0; i < operations; i++) {
                int result = nested ? x + 54 : override ? 3 * (x + 1) : x + 1;
                sum = sum * 1000003 + result;
                x++;
            }
            if (Sink.calls != operations || Sink.checksum != sum || state.value() != x
                || threw != (fail > 0 && fail <= Math.max(1, count)))
                throw new AssertionError(start + " " + count + " " + fail);
            checks++;
            digest = digest * 31 + sum + x;
        }
        public static String verify() {
            int[] starts = {Integer.MIN_VALUE, Integer.MIN_VALUE + 1, Integer.MAX_VALUE,
                Integer.MAX_VALUE - 1, 0, 1, -1, 239};
            for (int start : starts)
                for (int count : new int[] {0, 1, 2, 17, 100})
                    for (int fail : new int[] {0, 1, 2, 7, 100}) {
                        verify(start, count, fail, false, false);
                        verify(start, count, fail, true, false);
                        verify(start, count, fail, false, true);
                    }
            Random values = new Random(1456);
            for (int i = 0; i < 1000; i++)
                verify(values.nextInt(), 1 + values.nextInt(50), 0, i % 2 == 0, false);
            Counter cold = new Counter(91);
            Sink.reset(0);
            try {
                Loops.cold(cold, 10);
                throw new AssertionError("cold init did not fail");
            } catch (ExceptionInInitializerError expected) {
            }
            if (cold.value() != 92 || Sink.calls != 0)
                throw new AssertionError("lost cold increment");
            try {
                Loops.cold(cold, 10);
                throw new AssertionError("failed class accepted");
            } catch (NoClassDefFoundError expected) {
            }
            if (cold.value() != 93 || Sink.calls != 0)
                throw new AssertionError("lost failed-class increment");
            Counter init = new Counter(7);
            Hooks.counter = init;
            Sink.reset(0);
            Loops.initializedSink(init, 3);
            long initializedSum = (8L * 1000003 + 1001) * 1000003 + 1002;
            if (init.value() != 1002 || Sink.calls != 3 || Sink.checksum != initializedSum)
                throw new AssertionError("observer initialization was reordered");
            for (int length : new int[] {0, 1, 7}) {
                Counter counter = new Counter(Integer.MAX_VALUE);
                int[] out = new int[length];
                try {
                    Loops.array(counter, out);
                    if (length == 0)
                        throw new AssertionError("missing bounds failure");
                } catch (ArrayIndexOutOfBoundsException expected) {
                    if (length != 0)
                        throw expected;
                }
                int operations = Math.max(1, length);
                if (counter.value() != Integer.MAX_VALUE + operations)
                    throw new AssertionError("array exception lost counter");
                for (int i = 0; i < length; i++)
                    if (out[i] != Integer.MAX_VALUE + i + 1)
                        throw new AssertionError("array result");
                checks++;
            }
            Counter nullable = new Counter(17);
            try {
                Loops.array(nullable, null);
                throw new AssertionError("missing null failure");
            } catch (NullPointerException expected) {
            }
            if (nullable.value() != 18)
                throw new AssertionError("null array lost counter");
            checks++;
            return checks + ":" + digest + ":" + cold.value();
        }
    }
}

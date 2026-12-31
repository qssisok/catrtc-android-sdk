import com.catrtc.protobuf.Timestamp;
import java.lang.reflect.Method;
import org.junit.Test;
import java.util.Arrays;
import livekit.LivekitMetrics.MetricSample;
import livekit.LivekitMetrics.MetricsBatch;

/** Regression for the full-runtime host and both LiveKit RTC metrics collectors. */
public final class IsolatedMetricsTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("Incompatible timestamp or metric");
    }

    private static void roundTrip(long seconds, int nanos) throws Exception {
        com.google.protobuf.Timestamp host = com.google.protobuf.Timestamp.newBuilder()
                .setSeconds(seconds).setNanos(nanos).build();
        check(host.getDescriptorForType().getFullName().equals("google.protobuf.Timestamp"));
        Timestamp lite = Timestamp.parseFrom(host.toByteArray());
        check(lite.getSeconds() == seconds && lite.getNanos() == nanos);
        check(Arrays.equals(host.toByteArray(), lite.toByteArray()));
        check(com.google.protobuf.Timestamp.parseFrom(lite.toByteArray()).equals(host));

        Timestamp whole = Timestamp.newBuilder().setSeconds(seconds).build();
        Timestamp fraction = Timestamp.newBuilder().setNanos(nanos).build();
        MetricSample sample = MetricSample.newBuilder().setNormalizedTimestamp(whole)
                .mergeNormalizedTimestamp(fraction).build();
        MetricsBatch batch = MetricsBatch.newBuilder().setNormalizedTimestamp(whole)
                .mergeNormalizedTimestamp(fraction).build();
        check(MetricSample.parseFrom(sample.toByteArray()).getNormalizedTimestamp().equals(lite));
        check(MetricsBatch.parseFrom(batch.toByteArray()).getNormalizedTimestamp().equals(lite));
    }

    @Test
    public void fullHostCanUseBothMetricsCollectors() throws Exception {
        for (int nanos : new int[] {0, 1, 1_000, 1_000_000, 123_456_789, 999_999_999}) {
            roundTrip(1_700_000_000L, nanos);
        }
        Class<?> manager = Class.forName("io.livekit.android.room.metrics.RTCMetricsManagerKt");
        Method factory = manager.getDeclaredMethod("createMetricSample", long.class, Number.class);
        factory.setAccessible(true);
        MetricSample metric = (MetricSample) factory.invoke(null, 1_700_000_000_123L, 2.5f);
        check(metric.getTimestampMs() == 1_700_000_000_123L && metric.getValue() == 2.5f);
        System.out.println("PASS full and isolated Lite, six nanosecond values, both metrics and collector");
    }
}

package top.jast.miracastreceiver.legacy43.wfd;

import java.util.HashMap;
import java.util.Map;

/** 单消费者抖动重排窗口（移植自上游 RtpReorderBuffer.kt）：迟到 / 重复包不算 65535 个丢包。 */
final class RtpReorderBuffer {
    interface Sink {
        void onPayload(byte[] data, int length);

        void onGap(int lost);
    }

    private static final class Pending {
        final byte[] bytes;
        final long arrivedMs;

        Pending(byte[] bytes, long arrivedMs) {
            this.bytes = bytes;
            this.arrivedMs = arrivedMs;
        }
    }

    private final Sink sink;
    private final int maxPackets;
    private final long maxDelayMs;
    private final Map<Integer, Pending> pending = new HashMap<Integer, Pending>();
    private int expected = -1;
    long ignoredPackets = 0L;

    RtpReorderBuffer(Sink sink, int maxPackets, long maxDelayMs) {
        this.sink = sink;
        this.maxPackets = maxPackets;
        this.maxDelayMs = maxDelayMs;
    }

    void offer(int sequence, byte[] payload, long nowMs) {
        int seq = sequence & 0xFFFF;
        if (expected < 0) expected = seq;
        int distance = distance(seq);
        if (distance >= 0x8000 || pending.containsKey(seq)) {
            ignoredPackets++;
            return;
        }
        pending.put(seq, new Pending(payload, nowMs));
        drain(nowMs);
    }

    void drain(long nowMs) {
        while (!pending.isEmpty()) {
            Pending ready = pending.remove(expected);
            if (ready != null) {
                expected = (expected + 1) & 0xFFFF;
                sink.onPayload(ready.bytes, ready.bytes.length);
                continue;
            }
            Integer nearest = null;
            int nearestDistance = Integer.MAX_VALUE;
            for (Integer k : pending.keySet()) {
                int dd = distance(k);
                if (dd < nearestDistance) {
                    nearestDistance = dd;
                    nearest = k;
                }
            }
            long oldest = Long.MAX_VALUE;
            for (Pending p : pending.values()) {
                if (p.arrivedMs < oldest) oldest = p.arrivedMs;
            }
            if (pending.size() < maxPackets && nearestDistance < maxPackets && nowMs - oldest < maxDelayMs) return;
            sink.onGap(nearestDistance);
            expected = nearest;
        }
    }

    private int distance(int sequence) {
        return (sequence - expected) & 0xFFFF;
    }
}

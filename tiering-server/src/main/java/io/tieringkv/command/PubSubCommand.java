package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespPush;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.pubsub.PubSubBroker;
import io.tieringkv.pubsub.Subscriber;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.StorageEngine;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Pub/Sub 命令（ADR-0282 + ADR-0404 B2-P1-8/12）：
 * <ul>
 *   <li>严格输出标准顶层 3 元素确认帧（RESP2 {@code *3} / RESP3 {@code >3}），绝不外层套数组；</li>
 *   <li>多频道订阅/退订时首帧直返、其余 {@code N-1} 帧经 {@link ConnectionContext#enqueueExtraFrame} 同批次按序刷出；</li>
 *   <li>第 3 元素返回本连接累计订阅总数，并支持 0 参 {@code UNSUBSCRIBE}/{@code PUNSUBSCRIBE} 退订全部。</li>
 * </ul>
 */
public final class PubSubCommand implements Command {

    private final String name;
    private final PubSubBroker broker;

    public PubSubCommand(String name, PubSubBroker broker) {
        this.name = name;
        this.broker = broker;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        return switch (name) {
            case "publish" -> publish(args);
            case "subscribe" -> subscribe(args, false);
            case "unsubscribe" -> subscribe(args, true);
            case "psubscribe" -> pattern(args, false);
            case "punsubscribe" -> pattern(args, true);
            default -> RespError.unknownCommand(name);
        };
    }

    private RespValue publish(List<byte[]> args) {
        if (args.size() != 2) {
            return RespError.wrongArity(name);
        }
        int receivers = broker.publish(CommandUtil.text(args.get(0)),
                args.get(1));
        return new RespInteger(receivers);
    }

    private RespValue subscribe(List<byte[]> args,
                                boolean unsubscribe) {
        ConnectionContext context = ConnectionContext.current();
        Subscriber target = context != null ? context.subscriber() : sink();
        String kind = unsubscribe ? "unsubscribe" : "subscribe";
        if (args.isEmpty()) {
            if (!unsubscribe) {
                return RespError.wrongArity(name);
            }
            if (context == null) {
                return confirmation(context, kind, null, 0);
            }
            List<String> currentChannels = context.snapshotSubscribedChannels();
            if (currentChannels.isEmpty()) {
                return confirmation(context, kind, null, context.subscriptionCount());
            }
            RespValue first = null;
            for (String channel : currentChannels) {
                broker.unsubscribe(channel, target);
                int total = context.removeSubscribedChannel(channel);
                RespValue frame = confirmation(context, kind, channel, total);
                if (first == null) {
                    first = frame;
                } else {
                    context.enqueueExtraFrame(frame);
                }
            }
            return first;
        }
        RespValue first = null;
        for (byte[] channelBytes : args) {
            String channel = CommandUtil.text(channelBytes);
            int total;
            if (unsubscribe) {
                broker.unsubscribe(channel, target);
                total = context != null ? context.removeSubscribedChannel(channel) : 0;
            } else {
                broker.subscribe(channel, target);
                total = context != null
                        ? context.addSubscribedChannel(channel)
                        : broker.subscriberCount(channel);
            }
            RespValue frame = confirmation(context, kind, channel, total);
            if (first == null) {
                first = frame;
            } else if (context != null) {
                context.enqueueExtraFrame(frame);
            }
        }
        return first;
    }

    private RespValue pattern(List<byte[]> args,
                              boolean unsubscribe) {
        ConnectionContext context = ConnectionContext.current();
        Subscriber target = context != null ? context.subscriber() : sink();
        String kind = unsubscribe ? "punsubscribe" : "psubscribe";
        if (args.isEmpty()) {
            if (!unsubscribe) {
                return RespError.wrongArity(name);
            }
            if (context == null) {
                return confirmation(context, kind, null, 0);
            }
            List<String> currentPatterns = context.snapshotSubscribedPatterns();
            if (currentPatterns.isEmpty()) {
                return confirmation(context, kind, null, context.subscriptionCount());
            }
            RespValue first = null;
            for (String pat : currentPatterns) {
                broker.punsubscribe(pat, target);
                int total = context.removeSubscribedPattern(pat);
                RespValue frame = confirmation(context, kind, pat, total);
                if (first == null) {
                    first = frame;
                } else {
                    context.enqueueExtraFrame(frame);
                }
            }
            return first;
        }
        RespValue first = null;
        for (byte[] patternBytes : args) {
            String pat = CommandUtil.text(patternBytes);
            int total;
            if (unsubscribe) {
                broker.punsubscribe(pat, target);
                total = context != null ? context.removeSubscribedPattern(pat) : 0;
            } else {
                broker.psubscribe(pat, target);
                total = context != null
                        ? context.addSubscribedPattern(pat)
                        : broker.patternCount(pat);
            }
            RespValue frame = confirmation(context, kind, pat, total);
            if (first == null) {
                first = frame;
            } else if (context != null) {
                context.enqueueExtraFrame(frame);
            }
        }
        return first;
    }

    private static RespValue confirmation(ConnectionContext context,
                                          String kind,
                                          String target,
                                          int count) {
        RespValue targetVal = target == null
                ? RespNull.BULK_STRING
                : new RespBulkString(CommandUtil.bytes(target));
        RespInteger countVal = new RespInteger(count);
        if (context != null && context.version() == RespVersion.RESP3) {
            return new RespPush(kind, List.of(targetVal, countVal));
        }
        return new RespArray(List.of(
                new RespBulkString(CommandUtil.bytes(kind)),
                targetVal,
                countVal));
    }

    private static SubscriberSink sink() {
        return SubscriberSink.INSTANCE;
    }

    /** 默认队列订阅者：测试与 Phase 53 连接接线共用。 */
    public static final class SubscriberSink
            implements io.tieringkv.pubsub.Subscriber {

        private static final SubscriberSink INSTANCE =
                new SubscriberSink();
        private final BlockingQueue<Message> queue =
                new LinkedBlockingQueue<>();

        public record Message(String channel, byte[] payload) {
        }

        @Override
        public void onMessage(String channel, byte[] message) {
            queue.offer(new Message(channel, message.clone()));
        }

        public Message poll() {
            return queue.poll();
        }

        public int size() {
            return queue.size();
        }

        public void clear() {
            queue.clear();
        }
    }
}

package ai.resourcepack.dialogs.core;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * Notices another plugin taking every pack off a player
 * ({@code Player.removeResourcePacks()}).
 *
 * <p>The client says nothing when that happens and the server fires no event,
 * so ours were gone and believed to be there. It is read off the packet that
 * does it, which has had one name and one field, an optional id that is empty
 * for "all of them", since packs could be stacked at all (1.20.3). The
 * connection is found by type rather than by name, which every server
 * spells differently; where it is not found, nothing is noticed and everything
 * else works as it did.
 */
final class PackClears {

    private static final String HANDLER = "dialogengine_pack_clears";
    private static final String POP = "ClientboundResourcePackPopPacket";
    private static final String PUSH = "ClientboundResourcePackPushPacket";
    private static final String GAME = "packet_handler";

    private PackClears() {
    }

    /**
     * Calls {@code cleared} each time every pack is taken off {@code player}
     * and no other put on in the same breath, which is how
     * {@code setResourcePack} replaces them: that one is heard of when the
     * client answers for the new pack. On the connection's own thread.
     *
     * @param ours    whether a pack is one of our plugins', which put theirs
     *                back after a clear as well: one of those is not the
     *                reason for it
     * @param cleared told when it happened, in milliseconds
     */
    static void watch(Player player, Predicate<UUID> ours, LongConsumer cleared) {
        Channel channel;
        try {
            channel = channel(player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return;
        }
        if (channel == null) {
            return;
        }
        try {
            channel.eventLoop().execute(() -> {
                ChannelPipeline pipeline = channel.pipeline();
                if (pipeline.get(GAME) != null && pipeline.get(HANDLER) == null) {
                    pipeline.addBefore(GAME, HANDLER, new Watch(ours, cleared));
                }
            });
        } catch (RejectedExecutionException e) {
            // Gone already.
        }
    }

    static final class Watch extends ChannelOutboundHandlerAdapter {
        /** How long a pack put on after the clear still counts as part of it. */
        static final long BREATH_MILLIS = 250L;

        private final Predicate<UUID> ours;
        private final LongConsumer cleared;
        private boolean emptied;

        Watch(Predicate<UUID> ours, LongConsumer cleared) {
            this.ours = ours;
            this.cleared = cleared;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
            String name = message == null ? "" : message.getClass().getSimpleName();
            if (name.equals(PUSH)) {
                UUID pushed = emptied ? (UUID) value(message, UUID.class) : null;
                if (pushed == null || !ours.test(pushed)) {
                    emptied = false;
                }
            } else if (name.equals(POP) && !emptied
                    && value(message, Optional.class) instanceof Optional<?> id && id.isEmpty()) {
                emptied = true;
                long at = System.currentTimeMillis();
                ctx.executor().schedule(() -> {
                    if (emptied && ctx.channel().isActive()) {
                        emptied = false;
                        cleared.accept(at);
                    }
                }, BREATH_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            ctx.write(message, promise);
        }
    }

    /** The one field of this type a packet has, or null. */
    private static Object value(Object packet, Class<?> type) {
        for (Field field : packet.getClass().getDeclaredFields()) {
            if (field.getType() == type && !Modifier.isStatic(field.getModifiers())) {
                try {
                    field.setAccessible(true);
                    return field.get(packet);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    return null;
                }
            }
        }
        return null;
    }

    /** The player's connection: player handle, its listener, the listener's connection, the connection's channel. */
    private static Channel channel(Player player) throws ReflectiveOperationException {
        Object handle = player.getClass().getMethod("getHandle").invoke(player);
        for (Field listenerField : fields(handle.getClass())) {
            String type = listenerField.getType().getSimpleName();
            if (!type.equals("ServerGamePacketListenerImpl") && !type.equals("PlayerConnection")) {
                continue;
            }
            listenerField.setAccessible(true);
            Object listener = listenerField.get(handle);
            if (listener == null) {
                return null;
            }
            for (Field connectionField : fields(listener.getClass())) {
                String name = connectionField.getType().getSimpleName();
                if (!name.equals("Connection") && !name.equals("NetworkManager")) {
                    continue;
                }
                connectionField.setAccessible(true);
                Object connection = connectionField.get(listener);
                for (Field channelField : connection == null ? new java.util.ArrayList<Field>() : fields(connection.getClass())) {
                    if (channelField.getType() == Channel.class) {
                        channelField.setAccessible(true);
                        return (Channel) channelField.get(connection);
                    }
                }
            }
        }
        return null;
    }

    private static java.util.List<Field> fields(Class<?> type) {
        java.util.List<Field> out = new java.util.ArrayList<>();
        for (Class<?> at = type; at != null && at != Object.class; at = at.getSuperclass()) {
            for (Field field : at.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    out.add(field);
                }
            }
        }
        return out;
    }
}

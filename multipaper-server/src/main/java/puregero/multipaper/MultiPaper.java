// Modified 2026-12-13 for MultiPaper player chunk activity sampling.
package puregero.multipaper;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.saveddata.maps.MapIndex;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftChunk;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.HumanEntity;
import org.bukkit.event.inventory.InventoryCloseEvent;
import puregero.multipaper.config.MultiPaperConfiguration;
import puregero.multipaper.commands.MPDebugCommand;
import puregero.multipaper.externalserverprotocol.*;
import puregero.multipaper.externalserverprotocol.ExternalServerPacket;
import puregero.multipaper.externalserverprotocol.PlayerCreatePacket;
import puregero.multipaper.externalserverprotocol.PlayerRemovePacket;
import puregero.multipaper.mastermessagingprotocol.SharedDataPath;
import puregero.multipaper.mastermessagingprotocol.messages.masterbound.*;
import puregero.multipaper.mastermessagingprotocol.messages.serverbound.BooleanMessageReply;
import puregero.multipaper.mastermessagingprotocol.messages.serverbound.ChunkLoadedOnAnotherServerMessage;
import puregero.multipaper.mastermessagingprotocol.messages.serverbound.DataMessageReply;
import puregero.multipaper.mastermessagingprotocol.messages.serverbound.ServerBoundMessage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

public class MultiPaper {
    // Added 2026-12-14. Position reporting is separate from anonymous heat sampling.
    private static final boolean REPORT_POSITIONS = Boolean.getBoolean("multipaper.consolePositions");
    private static final boolean SAMPLE_PLAYER_CHUNKS = Boolean.getBoolean("multipaper.samplePlayerChunks");

    private static MultiPaperConnection multiPaperConnection = null;
    private static final Logger LOGGER = LogManager.getLogger(MultiPaper.class.getSimpleName());

    public static boolean levelDatNeedsSaving = false;
    private static long last1Seconds = System.currentTimeMillis();
    private static long last10Seconds = System.currentTimeMillis();

    public static MultiPaperConnection getConnection() {
        if (multiPaperConnection == null) {
            multiPaperConnection = new MultiPaperConnection();
        }

        return multiPaperConnection;
    }

    public static void tick() {
        MPDebugCommand.tick();

        for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            if (player.enderChestHandler != null) {
                player.enderChestHandler.tick();
            }
            if (player instanceof ExternalPlayer externalPlayer) {
                // Copied from Paper start - Configurable container update tick rate
                if (externalPlayer.containerMenu != externalPlayer.inventoryMenu && --externalPlayer.containerUpdateDelay <= 0) {
                    externalPlayer.containerMenu.broadcastChanges();
                    externalPlayer.containerUpdateDelay = externalPlayer.level().paperConfig().tickRates.containerUpdate;
                }
                // Copied from Paper end

            }
        }

        for (ExternalServer server : getConnection().getServersMap().values()) {
            if (server.getConnection() != null) {
                // This tick function must be run after the vanilla tick
                server.getConnection().tick();
            }
        }

        if (levelDatNeedsSaving) {
            levelDatNeedsSaving = false;
            LOGGER.info("A level.dat needs saving, all worlds are being force saved");
            for (ServerLevel level : MinecraftServer.getServer().getAllLevels()) {
                level.saveIncrementally(true);
            }
        }
        
        boolean hasBeen1Seconds = last1Seconds < System.currentTimeMillis() - 1000;

        if (hasBeen1Seconds) {
            last1Seconds = System.currentTimeMillis();
            if (SAMPLE_PLAYER_CHUNKS || REPORT_POSITIONS) {
                for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
                    if (isRealPlayer(player)) {
                        String world = player.level().getWorld().getName();
                        if (SAMPLE_PLAYER_CHUNKS) {
                            ChunkPos pos = player.chunkPosition();
                            getConnection().trySendIfActive(new PlayerChunkSampleMessage(world, pos.x(), pos.z()));
                        }
                        if (REPORT_POSITIONS) {
                            BlockPos pos = player.blockPosition();
                            getConnection().trySendIfActive(new ConsolePositionMessage(player.getUUID(),
                                    player.getScoreboardName(), world, pos.getX(), pos.getY(), pos.getZ()));
                        }
                    }
                }
            }
        }

        Bukkit.getWorlds().forEach(world -> {
            net.minecraft.world.level.storage.SavedDataStorage persistentData = ((CraftWorld) world).getHandle().getDataStorage();
            try {
                boolean shouldSave = persistentData.cache.values().stream()
                    .map(java.util.Optional::orElseThrow)
                    .anyMatch(value -> value instanceof MapIndex || (hasBeen1Seconds && value instanceof MapItemSavedData));
                if (shouldSave) persistentData.scheduleSave();
            } catch (ConcurrentModificationException e) {
                // Ignore - plugins doing async things (HuskSync specifically)
            }
        });

        MultiPaperAckBlockChangesHandler.tick();

        MultiPaperInventoryHandler.tick();

        if (MinecraftServer.getServer().getTickCount() % 20 == 0) {
            for (ServerLevel level : MinecraftServer.getServer().getAllLevels()) {
                broadcastPacketToExternalServers(new TimeUpdatePacket(level));
            }
        }

        RequestEntityPacket.tick();

        SendTickListPacket.tickDeferred();

        MultiPaperExternalBlocksHandler.tick();

        boolean hasBeen10Seconds = last10Seconds < System.currentTimeMillis() - 10000;

        if (hasBeen10Seconds) {
            last10Seconds = System.currentTimeMillis();

            MultiPaperStatHandler.sendIncreases();
        }

        MultiPaperPermissionSyncer.sync();
    }

    public static void sendTickTime(long time, double tps) {
        // Tick-time samples are transient; never stall the server tick while the Master reconnects.
        getConnection().trySendIfActive(new WriteTickTimeMessage(time, (float) tps));
    }

    public static CompletableFuture<Boolean> sendPlayerConnect(ServerPlayer player) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        getConnection().send(new PlayerConnectMessage(player.getUUID()), message -> {
            boolean connected = ((BooleanMessageReply) message).result;
            if (connected) {
                getConnection().registerPlayerSession(player);
            }
            future.complete(connected);
        });
        return future;
    }

    public static void sendPlayerDisconnect(ServerPlayer player) {
        if (!player.hasRegisteredOnMaster) {
            return;
        }
        player.hasRegisteredOnMaster = false;
        getConnection().retirePlayerSession(player.getUUID(), PlayerSyncSession.getSessionId(player));
        getConnection().send(new PlayerDisconnectMessage(player.getUUID()));
    }

    public static void onStart(SocketAddress bindAddress) {
        getConnection().setStartMessage(new StartMessage(
                System.getProperty("server.address", ((InetSocketAddress) bindAddress).getAddress().getHostAddress()),
                ((InetSocketAddress) bindAddress).getPort()
        ));
    }
    
    public static void runSync(Runnable runnable) {
        if (MinecraftServer.getServer() == null) {
            // Wait a bit for the server to start up
            CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS).execute(() -> runSync(runnable));
            return;
        }

        MinecraftServer.getServer().scheduleOnMain(runnable);
    }

    public static void forEachExternalServer(Consumer<ExternalServer> externalServerConsumer) {
        getConnection().getServersMap().values().forEach(externalServerConsumer);
    }

    public static void broadcastPacketToExternalServers(ExternalServerPacket packet) {
        broadcastPacketToExternalServers(getConnection().getServersMap().values(), packet);
    }

    public static void broadcastPacketToExternalServers(Collection<ExternalServer> externalServers, ExternalServerPacket packet) {
        broadcastPacketToExternalServers(externalServers, () -> packet);
    }

    public static void broadcastPacketToExternalServers(Collection<ExternalServer> externalServers, Supplier<ExternalServerPacket> generatePacketIfNeeded) {
        if (!externalServers.isEmpty()) {
            ExternalServerPacket packet = generatePacketIfNeeded.get();
            externalServers.forEach(externalServer -> {
                if (!externalServer.isMe() && externalServer.getConnection() != null && externalServer.getConnection().isOpen()) {
                    externalServer.getConnection().send(packet);
                }
            });
        }
    }

    public static void broadcastPacketToExternalServers(String world, ExternalServerPacket packet) {
        forEachExternalServer(externalServer -> {
            if (externalServer.getConnection() != null && externalServer.getConnection().isOpen() && externalServer.getConnection().subscribedWorlds.contains(world)) {
                externalServer.getConnection().send(packet);
            }
        });
    }

    public static void broadcastPacketToExternalServers(ServerPlayer player, ExternalServerPacket packet) {
        if (player instanceof ExternalPlayer || player.didMultiPaperJoin) {
            broadcastPacketToExternalServers(player.level().getWorld().getName(), packet);
        }
    }

    public static void onPlayerJoin(ServerPlayer player) {
        player.didMultiPaperJoin = true;
        if (player.enderChestHandler != null) {
            player.enderChestHandler.initialize();
        }
        PlayerCreatePacket.sendPlayer(player,
                getConnection().getServersMap().values().stream()
                        .map(ExternalServer::getConnection)
                        .filter(connection -> connection != null && connection.isOpen() && connection.subscribedWorlds.contains(player.level().getWorld().getName()))
                        .toArray(ExternalServerConnection[]::new)
        );
    }

    public static void onPlayerDisconnect(ServerPlayer player) {
        if (!(player instanceof ExternalPlayer) && player.didMultiPaperJoin) {
            broadcastPacketToExternalServers(player, new PlayerRemovePacket(player));
        }
        if (MultiPaper.isRealPlayer(player)) {
            // PlayerList calls this after sending the final player snapshot to the Master.
            sendPlayerDisconnect(player);
        }
    }

    public static boolean isRealPlayer(Entity entity) {
        return entity instanceof ServerPlayer && !(entity instanceof ExternalPlayer);
    }

    public static boolean isRealPlayer(org.bukkit.entity.Entity bukkitEntity) {
        return isRealPlayer(((CraftEntity) bukkitEntity).getHandle());
    }

    public static boolean isExternalPlayer(Entity entity) {
        return entity instanceof ExternalPlayer;
    }

    public static boolean isExternalPlayer(org.bukkit.entity.Entity bukkitEntity) {
        return isExternalPlayer(((CraftEntity) bukkitEntity).getHandle());
    }

    public static byte[] nbtToBytes(CompoundTag compoundTag) throws IOException {
        if (compoundTag == null) {
            return new byte[0];
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        NbtIo.write(compoundTag, new DataOutputStream(buffer));
        return buffer.toByteArray();
    }

    public static CompoundTag nbtFromBytes(byte[] data) throws IOException {
        return NbtIo.read(new DataInputStream(new ByteArrayInputStream(data)));
    }

    public static CompoundTag itemStackToNBT(net.minecraft.world.item.ItemStack itemStack) {
        // Empty stacks cannot be encoded by the 26.3 item codec (air with count 0 is invalid).
        // An empty compound, with the inventory slot stored alongside it by callers, is the
        // wire representation for clearing an inventory slot.
        if (itemStack.isEmpty()) {
            return new CompoundTag();
        }
        return (CompoundTag) net.minecraft.world.item.ItemStack.CODEC.encodeStart(
            org.bukkit.craftbukkit.CraftRegistry.getMinecraftRegistry().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), itemStack
        ).getOrThrow();
    }

    public static net.minecraft.world.item.ItemStack itemStackFromNBT(CompoundTag tag) {
        // Empty inventory entries only carry their Slot field. Older peers may also send an
        // explicit air entry, which 26.3 no longer accepts through ItemStack.CODEC.
        if (!tag.contains("id") || tag.getString("id").equals("minecraft:air")) {
            return net.minecraft.world.item.ItemStack.EMPTY;
        }
        return net.minecraft.world.item.ItemStack.CODEC.parse(
            org.bukkit.craftbukkit.CraftRegistry.getMinecraftRegistry().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), tag
        ).getOrThrow();
    }

    public static CompletableFuture<Void> flushMasterConnectionAsync() {
        // Send and await a ping packet to ensure that all the queued packets in both directions have been fully flushed and handled
        return MultiPaper.getConnection().sendAndAwaitReply(new PingMessage(), BooleanMessageReply.class).thenRun(() -> {});
    }

    public static boolean isChunkExternal(Chunk chunk) {
        return chunk != null && ((CraftChunk) chunk).getHandle(ChunkStatus.EMPTY) instanceof LevelChunk levelChunk && isChunkExternal(levelChunk);
    }

    public static boolean isChunkExternal(LevelChunk chunk) {
        return chunk != null && isChunkExternal(getChunkHolder(chunk));
    }

    public static boolean isChunkExternal(ServerLevel level, BlockPos pos) {
        return isChunkExternal(((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4)));
    }

    public static boolean isChunkExternal(NewChunkHolder newChunkHolder) {
        return newChunkHolder != null && newChunkHolder.externalOwner != null && !newChunkHolder.externalOwner.isMe();
    }

    public static boolean isChunkLocal(Chunk chunk) {
        return chunk != null && ((CraftChunk) chunk).getHandle(ChunkStatus.EMPTY) instanceof LevelChunk levelChunk && isChunkLocal(levelChunk);
    }

    public static boolean isChunkLocal(LevelChunk chunk) {
        return chunk != null && isChunkLocal(getChunkHolder(chunk));
    }

    public static boolean isChunkLocal(ServerLevel level, BlockPos pos) {
        return isChunkLocal(((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4)));
    }

    public static boolean isChunkLocal(NewChunkHolder newChunkHolder) {
        return newChunkHolder != null && newChunkHolder.externalOwner != null && newChunkHolder.externalOwner.isMe();
    }

    public static CompoundTag readChunk(ChunkPos chunkPos, ServerLevel serverLevel) throws IOException {
        return readRegionFileNBT(serverLevel, "region", chunkPos);
    }

    public static void writeChunk(ChunkPos chunkPos, ServerLevel serverLevel, CompoundTag compoundTag) throws IOException {
        writeRegionFileNBT(serverLevel, "region", chunkPos, compoundTag);
    }

    public static CompletableFuture<byte[]> forceReadChunk(String world, String path, int cx, int cz) {
        return getConnection().sendAndAwaitReply(new ForceReadChunkMessage(world, path, cx, cz), DataMessageReply.class).thenApply(message -> message.data);
    }

    static CompletableFuture<DataInputStream> readPeerDataOrMaster(CompletableFuture<DataInputStream> peerRead, Supplier<CompletableFuture<byte[]>> masterRead) {
        return peerRead.handle((data, error) -> {
            if (error == null && data != null) {
                return CompletableFuture.completedFuture(data);
            }
            return masterRead.get().thenApply(MultiPaper::dataInputStreamFromDeflatedBytes);
        }).thenCompose(future -> future);
    }

    private static DataInputStream dataInputStreamFromDeflatedBytes(byte[] data) {
        return data.length == 0 ? null : new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)));
    }

    public static CompletableFuture<DataInputStream> readRegionFileAsync(String world, String path, int cx, int cz) {
        if (path.equals("region")) {
            World bukkitWorld = Bukkit.getWorld(world);
            if (bukkitWorld == null || MultiPaper.getChunkHolder(world, cx, cz) == null) {
                if (Bukkit.getPluginManager().getPlugin("Dynmap") == null) {
                    // Dynmap uses this, so don't log for Dynmap servers
                    LOGGER.warn(Thread.currentThread() + " has no chunk holder for reading chunk " + world + "," + path + "," + cx + "," + cz + ", reading it straight from disk instead");
                }

                return forceReadChunk(world, path, cx, cz).thenApply(MultiPaper::dataInputStreamFromDeflatedBytes);
            }
        }

        return getConnection().sendAndAwaitReply(new ReadChunkMessage(world, path, cx, cz), ServerBoundMessage.class).thenCompose(message -> {
            if (message instanceof ChunkLoadedOnAnotherServerMessage chunkLoadedOnAnotherServerMessage) {
                if (!path.equals("region") && !path.equals("entities")) {
                    throw new IllegalArgumentException("Cannot load a " + path + " chunk from an external server");
                }
                ExternalServer server = getConnection().getServersMap().get(chunkLoadedOnAnotherServerMessage.server);
                ExternalServerConnection peerConnection = server == null ? null : server.getConnection();
                if (peerConnection == null || !peerConnection.getChannel().isActive()) {
                    LOGGER.warn("Tried to request a chunk " + world + "," + path + "," + cx + "," + cz + " from " + chunkLoadedOnAnotherServerMessage.server + ", but we are not connected to them!");
                    return readPeerDataOrMaster(CompletableFuture.completedFuture(null), () -> forceReadChunk(world, path, cx, cz));
                }

                CompletableFuture<DataInputStream> future = new CompletableFuture<>();
                if (path.equals("region")) {
                    peerConnection.requestChunk(world, cx, cz, inputStream -> {
                        future.complete(inputStream);
                    });
                } else if (path.equals("entities")) {
                    peerConnection.requestEntities(world, cx, cz, future::complete);
                } else {
                    throw new IllegalArgumentException("Cannot load a " + path + " chunk from an external server");
                }
                return readPeerDataOrMaster(future, () -> forceReadChunk(world, path, cx, cz));
            } else if (message instanceof DataMessageReply dataMessageReply) {
                return CompletableFuture.completedFuture(dataInputStreamFromDeflatedBytes(dataMessageReply.data));
            } else {
                throw new IllegalArgumentException("Unexpected message reply " + message);
            }
        });
    }

    public static DataInput readRegionFile(String world, String path, int cx, int cz) {
        try {
            return readRegionFileAsync(world, path, cx, cz).get(20, TimeUnit.SECONDS);
        } catch (TimeoutException timeoutException) {
            LOGGER.warn("Timed out reading " + world + "," + path + "," + cx + "," + cz + ", retrying...");
            return readRegionFile(world, path, cx, cz);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static void writeRegionFile(String world, String path, int cx, int cz, byte[] bytes) throws IOException {
        writeRegionFile(world, path, cx, cz, bytes, false);
    }

    public static void writeRegionFile(String world, String path, int cx, int cz, byte[] bytes, boolean isTransientEntities) throws IOException {
        try {
            writeRegionFileAsync(world, path, cx, cz, bytes, isTransientEntities).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while persisting " + path + " chunk " + cx + "," + cz + " in world " + world, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException failure) {
                throw failure;
            }
            throw new IOException("Could not confirm persistence of " + path + " chunk " + cx + "," + cz + " in world " + world, e.getCause());
        }
    }

    private static CompletableFuture<Void> writeRegionFileAsync(String world, String path, int cx, int cz, byte[] bytes,
                                                                boolean isTransientEntities) throws IOException {
        if (bytes.length > 0) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try (DeflaterOutputStream compressed = new DeflaterOutputStream(buffer)) {
                compressed.write(bytes);
            }
            bytes = buffer.toByteArray();
        }

        return getConnection().sendAndAwaitReply(new WriteChunkMessage(world, path, cx, cz, bytes, isTransientEntities),
                BooleanMessageReply.class).handle((reply, error) -> {
            if (error != null) {
                throw new CompletionException(new IOException("Could not confirm persistence of " + path + " chunk "
                        + cx + "," + cz + " in world " + world, error));
            }
            if (!reply.result) {
                throw new CompletionException(new IOException("Master rejected persistence of " + path + " chunk "
                        + cx + "," + cz + " in world " + world));
            }
            return null;
        });
    }

    public static CompoundTag readRegionFileNBT(File path, ChunkPos chunkPos) throws IOException {
        return readRegionFileNBT(getWorld(path), path.getName(), chunkPos.x(), chunkPos.z());
    }

    public static CompoundTag readRegionFileNBT(ServerLevel serverLevel, String path, ChunkPos chunkPos) throws IOException {
        return readRegionFileNBT(serverLevel.getWorld().getName(), path, chunkPos.x(), chunkPos.z());
    }

    public static CompoundTag readRegionFileNBT(String world, String path, int cx, int cz) throws IOException {
        DataInput in = readRegionFile(world, path, cx, cz);

        return in == null ? null : NbtIo.read(in);
    }
 
    public static void writeRegionFileNBT(File path, ChunkPos chunkPos, CompoundTag compoundTag) throws IOException {
        writeRegionFileNBT(getWorld(path), path.getName(), chunkPos.x(), chunkPos.z(), compoundTag);
    }

    public static void writeRegionFileNBT(ServerLevel serverLevel, String path, ChunkPos chunkPos, CompoundTag compoundTag) throws IOException {
        writeRegionFileNBT(serverLevel.getWorld().getName(), path, chunkPos.x(), chunkPos.z(), compoundTag);
    }

    public static void writeRegionFileNBT(String world, String path, int cx, int cz, CompoundTag compoundTag) throws IOException {
        writeRegionFile(world, path, cx, cz, nbtToBytes(compoundTag), compoundTag != null && compoundTag.contains("multipaper.transient"));
    }

    public static CompletableFuture<Void> writeRegionFileNBTAsync(String world, String path, int cx, int cz,
                                                                  CompoundTag compoundTag) throws IOException {
        return writeRegionFileAsync(world, path, cx, cz, nbtToBytes(compoundTag),
                compoundTag != null && compoundTag.contains("multipaper.transient"));
    }

    public static CompoundTag readLevel(String world) throws IOException {
        byte[] data = getConnection().sendAndAwaitReply(new ReadLevelMessage(world), DataMessageReply.class).thenApply(message -> message.data).join();

        return data.length == 0 ? null : NbtIo.readCompressed(new ByteArrayInputStream(data), net.minecraft.nbt.NbtAccounter.unlimitedHeap());
    }

    public static void writeLevel(String world, CompoundTag compoundTag) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        NbtIo.writeCompressed(compoundTag, buffer);
        getConnection().send(new WriteLevelMessage(world, buffer.toByteArray()), message -> { /* do nothing */ });
    }

    public static String readJson(String name) throws IOException {
        if (MultiPaperConfiguration.get().syncSettings.syncJsonFiles) {
            return getConnection().sendAndAwaitReply(new ReadJsonMessage(name), DataMessageReply.class).thenApply(message -> new String(message.data, StandardCharsets.UTF_8)).join();
        } else if (new File(name).isFile()) {
            return Files.readString(new File(name).toPath());
        } else {
            return null;
        }
    }

    public static void writeJson(String name, String json) throws IOException {
        if (MultiPaperConfiguration.get().syncSettings.syncJsonFiles) {
            getConnection().send(new WriteJsonMessage(name, json.getBytes(StandardCharsets.UTF_8)), message -> { /* do nothing */ });
        } else {
            Files.writeString(new File(name).toPath(), json);
        }
    }

    public static CompoundTag readPlayer(String world, String uuid) throws IOException {
        byte[] data = getConnection().sendAndAwaitReply(new ReadPlayerMessage(world, uuid), DataMessageReply.class).thenApply(message -> message.data).join();

        return data.length == 0 ? null : NbtIo.readCompressed(new ByteArrayInputStream(data), net.minecraft.nbt.NbtAccounter.unlimitedHeap());
    }

    public static void writePlayer(String world, String uuid, CompoundTag compoundTag) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        NbtIo.writeCompressed(compoundTag, buffer);
        getConnection().send(new WritePlayerMessage(world, uuid, buffer.toByteArray()), reply -> {
            if (!(reply instanceof BooleanMessageReply result) || !result.result) {
                LOGGER.error("Master rejected saving player {} in world {}", uuid, world);
            }
        });
    }

    public static String readAdvancements(String world, String uuid) {
        return getConnection().sendAndAwaitReply(new ReadAdvancementMessage(world, uuid), DataMessageReply.class).thenApply(message -> new String(message.data, StandardCharsets.UTF_8)).join();
    }

    public static void writeAdvancements(String world, String uuid, String json) {
        getConnection().send(new WriteAdvancementsMessage(world, uuid, json.getBytes(StandardCharsets.UTF_8)), message -> { /* do nothing */ });
    }

    public static String readStats(String world, String uuid) {
        return getConnection().sendAndAwaitReply(new ReadStatsMessage(world, uuid), DataMessageReply.class).thenApply(message -> new String(message.data, StandardCharsets.UTF_8)).join();
    }

    public static void writeStats(String world, String uuid, String json) {
        getConnection().send(new WriteStatsMessage(world, uuid, json.getBytes(StandardCharsets.UTF_8)), message -> { /* do nothing */ });
    }

    public static DataInputStream readUid(String world) throws IOException {
        return getConnection().sendAndAwaitReply(new ReadUidMessage(world), DataMessageReply.class).thenApply(message -> new DataInputStream(new ByteArrayInputStream(message.data))).join();
    }

    // MultiPaper start - every backend must agree on a world's UUID, or packets that address worlds by UUID cannot be routed
    private static final Map<String, UUID> worldUids = new java.util.concurrent.ConcurrentHashMap<>();

    public static UUID getWorldUid(String world) {
        return worldUids.computeIfAbsent(world, MultiPaper::resolveWorldUid);
    }

    private static UUID resolveWorldUid(String world) {
        try (DataInputStream in = readUid(world)) {
            if (in.available() >= 16) {
                return new UUID(in.readLong(), in.readLong());
            }
            throw new IllegalStateException("Master returned an invalid shared uid for world '" + world + "' (" + in.available() + " bytes)");
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Failed to read the shared uid of world '" + world + "' from Master; refusing to start with a backend-local UUID", e);
        }
    }
    // MultiPaper end - every backend must agree on a world's UUID

    public static void writeUid(String world, byte[] data) throws IOException {
        getConnection().send(new WriteUidMessage(world, data), message -> { /* do nothing */ });
    }

    public static byte[] readData(String path) {
        final String sharedPath;
        try {
            sharedPath = SharedDataPath.fromLocalPath(path);
        } catch (IOException e) {
            throw new RuntimeException("Failed to map saved-data path to the shared world", e);
        }
        if (getConnection().dataCache.containsKey(sharedPath)) {
            return getConnection().dataCache.remove(sharedPath);
        }

        return getConnection().sendAndAwaitReply(new ReadDataMessage(sharedPath), DataMessageReply.class).thenApply(message -> message.data).join();
    }

    /** Request shared data without waiting for a Master connection on the server thread. */
    public static CompletableFuture<byte[]> tryReadDataAsync(String path) throws IOException {
        String sharedPath = SharedDataPath.fromLocalPath(path);
        MultiPaperConnection master = getConnection();
        byte[] cached = master.dataCache.remove(sharedPath);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        return master.trySendAndAwaitReply(new ReadDataMessage(sharedPath), DataMessageReply.class)
                .thenApply(reply -> reply.data);
    }

    public static void writeData(String path, CompoundTag compoundTag) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        NbtIo.writeCompressed(compoundTag, buffer);
        getConnection().send(new WriteDataMessage(SharedDataPath.fromLocalPath(path), buffer.toByteArray()), message -> { /* do nothing */ });
    }

    /** Writes shared transaction data and returns only after the Master confirms its atomic disk write. */
    public static void writeDataAndAwait(String path, CompoundTag compoundTag) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        NbtIo.writeCompressed(compoundTag, buffer);
        try {
            BooleanMessageReply reply = getConnection().sendAndAwaitReply(
                    new WriteDataMessage(SharedDataPath.fromLocalPath(path), buffer.toByteArray()), BooleanMessageReply.class).get();
            if (!reply.result) throw new IOException("Master rejected durable data write: " + path);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for durable data write: " + path, e);
        } catch (ExecutionException e) {
            throw new IOException("Could not confirm durable data write: " + path, e);
        }
    }

    private static String getWorld(File path) {
        do {
            path = path.getParentFile();
        } while (path.getName().startsWith("DIM"));
        return path.getName();
    }

    public static void lockChunk(NewChunkHolder newChunkHolder) {
        getConnection().send(new LockChunkMessage(newChunkHolder.world.getWorld().getName(), newChunkHolder.chunkX, newChunkHolder.chunkZ));
        newChunkHolder.hasExternalLockRequest = true;
    }

    public static void unlockChunk(NewChunkHolder newChunkHolder, ChunkAccess chunkAccess, ChunkEntitySlices chunkEntitySlices) {
        unlockChunk(newChunkHolder, chunkAccess, chunkEntitySlices, true);
    }

    /** Releases a chunk after Paper's unload-save future completed; the live block entity map is already unloaded. */
    public static boolean unlockChunkAfterPersistedUnload(NewChunkHolder newChunkHolder, ChunkAccess chunkAccess, ChunkEntitySlices chunkEntitySlices) {
        return unlockChunk(newChunkHolder, chunkAccess, chunkEntitySlices, false);
    }

    private static boolean unlockChunk(NewChunkHolder newChunkHolder, ChunkAccess chunkAccess, ChunkEntitySlices chunkEntitySlices, boolean persistChunk) {
        if (!prepareHandoff(newChunkHolder, chunkAccess, chunkEntitySlices, persistChunk)) return false;
        getConnection().send(new UnlockChunkMessage(newChunkHolder.world.getWorld().getName(), newChunkHolder.chunkX, newChunkHolder.chunkZ));
        newChunkHolder.multiPaperOwnerKnown = true;
        newChunkHolder.externalOwner = null;
        newChunkHolder.hasExternalLockRequest = false;
        return true;
    }

    static boolean prepareHandoff(NewChunkHolder newChunkHolder, ChunkAccess chunkAccess,
                                  ChunkEntitySlices chunkEntitySlices, boolean persistChunk) {
        if (chunkAccess instanceof LevelChunk levelChunk && MultiPaper.isChunkLocal(newChunkHolder)) {
            // Do not let an older asynchronous autosave land after the final ownership snapshot.
            if (persistChunk && !MultiPaperChunkHandler.persistence(newChunkHolder).isDone()) return false;
            if (!MultiPaperExternalBlocksHandler.persistTicksBeforeUnlock(levelChunk)) {
                // Keep the Master lock until a durable sender recovery copy exists.
                return false;
            }
            if (persistChunk && !persistChunkBeforeUnlock(levelChunk)) {
                // Ownership must not move to a backend that would read an older chunk image.
                return false;
            }
            if (chunkEntitySlices != null) {
                java.util.Arrays.stream(chunkEntitySlices.getRawEntities()).forEach(MultiPaperEntitiesHandler::onEntityUnlock);
            }
            broadcastPacketToExternalServers(newChunkHolder.externalEntitiesSubscribers, () -> new SendEntitiesPacket(levelChunk, chunkEntitySlices));
            broadcastPacketToExternalServers(newChunkHolder.externalSubscribers, () -> new SendTickListPacket(levelChunk));
            ServerLevel level = (ServerLevel) levelChunk.getLevel();
            for (BlockPos center : level.getRaids().getRaidCentersInChunk(levelChunk.getPos())) {
                net.minecraft.world.entity.raid.Raid raid = level.getRaidAt(center);
                if (raid != null) RaidUpdatePacket.broadcastUpdate(level, raid);
            }
            for (BlockEntity blockEntity : levelChunk.getBlockEntities().values()) {
                if (blockEntity instanceof Container container) {
                    List<HumanEntity> viewers = container.getViewers();
                    if (!viewers.isEmpty()) {
                        for (HumanEntity viewer : new ArrayList<>(container.getViewers())) {
                            if (viewer instanceof CraftPlayer craftPlayer) {
                                craftPlayer.closeInventory(InventoryCloseEvent.Reason.UNLOADED);
                            }
                        }
                    }
                }
            }
        }
        return true;
    }

    public static void willSaveChunk(ServerLevel level, int x, int z) {
        getConnection().send(new WillSaveChunkLaterMessage(level.getWorld().getName(), x, z));
    }

    /** Persist the authoritative block and chunk state before Master can hand ownership over. */
    private static boolean persistChunkBeforeUnlock(LevelChunk chunk) {
        ServerLevel level = (ServerLevel) chunk.getLevel();
        try {
            CompoundTag serialized = SerializableChunkData.copyOf(level, chunk).write();
            willSaveChunk(level, chunk.getPos().x(), chunk.getPos().z());
            writeChunk(chunk.getPos(), level, serialized);
            return true;
        } catch (Exception failure) {
            LOGGER.error("Could not persist chunk {} in world {} before releasing ownership; retaining Master lock",
                    chunk.getPos(), level.getWorld().getName(), failure);
            return false;
        }
    }

    public static byte[] nbtCompressToBytes(CompoundTag compoundTag) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        DeflaterOutputStream deflaterOutputStream = new DeflaterOutputStream(buffer);
        NbtIo.write(compoundTag, new DataOutputStream(deflaterOutputStream));
        deflaterOutputStream.close();
        return buffer.toByteArray();
    }

    public static CompoundTag nbtDecompressFromBytes(byte[] data) throws IOException {
        return NbtIo.read(new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data))));
    }

    public static ChunkAccess getChunkAccess(String world, int cx, int cz) {
        CraftWorld bukkitWorld = ((CraftWorld) Bukkit.getWorld(world));

        ChunkAccess chunkAccess = bukkitWorld != null ? bukkitWorld.getHandle().getChunkIfLoaded(cx, cz) : null;
        if (chunkAccess == null) {
            NewChunkHolder holder = getChunkHolder(world, cx, cz);
            if (holder != null) {
                chunkAccess = holder.getCurrentChunk();

                if (chunkAccess instanceof ImposterProtoChunk) {
                    chunkAccess = ((ImposterProtoChunk) chunkAccess).getWrapped();
                }
            }
        }

        return chunkAccess;
    }

    public static ChunkAccess getChunkAccess(String world, BlockPos pos) {
        return getChunkAccess(world, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static NewChunkHolder getChunkHolder(String world, BlockPos pos) {
        return getChunkHolder(world, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static NewChunkHolder getChunkHolder(UUID world, BlockPos pos) {
        return getChunkHolder(world, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static NewChunkHolder getChunkHolder(ServerLevel level, BlockPos pos) {
        return getChunkHolder(level, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static NewChunkHolder getChunkHolder(String world, int x, int z) {
        CraftWorld craftWorld = ((CraftWorld) Bukkit.getWorld(world));
        return craftWorld != null ? getChunkHolder(craftWorld.getHandle(), x, z) : null;
    }

    public static NewChunkHolder getChunkHolder(UUID world, int x, int z) {
        CraftWorld craftWorld = ((CraftWorld) Bukkit.getWorld(world));
        return craftWorld != null ? getChunkHolder(craftWorld.getHandle(), x, z) : null;
    }

    public static NewChunkHolder getChunkHolder(ServerLevel level, int x, int z) {
        return ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(x, z);
    }

    public static NewChunkHolder getChunkHolder(LevelChunk chunk) {
        return ((ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemLevelChunk) chunk).moonrise$getChunkHolder();
    }

    public static NewChunkHolder getChunkHolder(Entity entity) {
        return getChunkHolder((ServerLevel) entity.level(), entity.chunkPosition().x(), entity.chunkPosition().z());
    }

    public static void chunkChangedStatus(ServerLevel level, ChunkPos pos, ChunkStatus status) {
        getConnection().send(new ChunkChangedStatusMessage(level.getWorld().getName(), pos.x(), pos.z(), status.toString()));
    }

    public static void setPort(int port) {
        getConnection().setPort(port);
    }
}

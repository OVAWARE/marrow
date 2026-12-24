package com.marrow.mc264;

import com.marrow.hostcore.DualSpscRing;
import com.marrow.hostcore.HostAbi;
import com.marrow.hostcore.HostCoreRuntime;
import com.marrow.hostcore.HostDiagRing;
import com.marrow.hostcore.InputDpiNormalizer;
import com.marrow.hostcore.ItemDef88;
import com.marrow.hostcore.McntDefs;
import com.marrow.hostcore.OffHeapRegion;
import com.marrow.hostcore.VersionPolicy;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import java.nio.file.Path;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Direct-compiled, zero-reflection Minecraft {@code 26.4.1} host adapter.
 *
 * <p>Static entrypoints are invoked by {@link com.marrow.hostcore.Mc264Hooks}. Minecraft API
 * changes on future releases surface directly as {@code javac} errors instead of runtime
 * {@code MVMAP} or {@code MethodHandle} failures.
 */
public final class Mc264Adapter implements HostCoreRuntime.ServerCommandListener {
    private static volatile Mc264Adapter active;

    private final HostCoreRuntime runtime;
    private final RenderpearlWorldBridge worldBridge = new RenderpearlWorldBridge();
    private volatile Minecraft client;
    private volatile MinecraftServer server;
    private volatile boolean marrowScreenOpen;
    private int lastFbWidth;
    private int lastFbHeight;
    private int mouseButtons;
    private boolean overlayMouseCaptured;

    public Mc264Adapter(HostCoreRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    public static Mc264Adapter active() {
        return active;
    }

    public HostCoreRuntime runtime() {
        return runtime;
    }

    /** Returns the canonical {@code Renderpearl} / {@code MRHI} world-render bridge. */
    public RenderpearlWorldBridge worldBridge() {
        return worldBridge;
    }

    public Minecraft client() {
        return client;
    }

    public MinecraftServer server() {
        return server;
    }

    public void install() {
        runtime.setBlockDefIdResolver(obj -> {
            if (obj instanceof MarrowBlock mb) {
                return mb.wireDefId();
            }
            if (obj instanceof BlockState bs && bs.getBlock() instanceof MarrowBlock mb) {
                return mb.wireDefId();
            }
            return 0;
        });
        runtime.setClientCommandListener(new HostCoreRuntime.ClientCommandListener() {
            @Override
            public void onOpenScreen(int player, int screenId, int dim, long pos64, boolean open) {
                handleOpenScreen(open);
            }

            @Override
            public boolean onClientCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                if (opcode == HostAbi.CMD_MRHI_SUBMIT) {
                    if (payload == null || length < RenderpearlMrhiReplayer.HEADER_BYTES
                        || offset < 0 || offset + length > payload.length) {
                        runtime.diagnostics().warn("MRHI_SUBMIT_BAD", "Dropped malformed CMD_MRHI_SUBMIT len=" + length);
                        return true;
                    }
                    java.nio.ByteBuffer direct = java.nio.ByteBuffer.allocateDirect(length);
                    direct.put(payload, offset, length).flip();
                    boolean copyScene = (flags & RenderpearlWorldBridge.SUBMIT_FLAG_COPY_SCENE_COLOR) != 0;
                    boolean postGui = (flags & RenderpearlWorldBridge.SUBMIT_FLAG_POST_GUI) != 0;
                    worldBridge.enqueueStream(java.lang.foreign.MemorySegment.ofBuffer(direct), copyScene, postGui);
                    return true;
                }
                if (opcode == HostAbi.CMD_MRHI_RESOURCE) {
                    if (payload == null || length < 16 || offset < 0 || offset + length > payload.length) {
                        runtime.diagnostics().warn("MRHI_RES_BAD", "Dropped malformed CMD_MRHI_RESOURCE len=" + length);
                        return true;
                    }
                    worldBridge.enqueueResourceCommand(java.util.Arrays.copyOfRange(payload, offset, offset + length));
                    return true;
                }
                return opcode == HostAbi.CMD_OPEN_SCREEN;
            }
        });
        runtime.setServerCommandListener(this);
        runtime.setPackSourceWrapper(sources -> MarrowPackResources.wrapSources(sources, runtime.getVirtualPack()));
        active = this;
    }

    public void uninstall() {
        runtime.setPackSourceWrapper(null);
        runtime.setServerCommandListener(null);
        runtime.setClientCommandListener(null);
        worldBridge.close();
        marrowScreenOpen = false;
        if (active == this) {
            active = null;
        }
        client = null;
        server = null;
    }

    private void handleOpenScreen(boolean open) {
        this.marrowScreenOpen = open;
        Minecraft mc = this.client;
        syncScreenOpenFlag(mc);
        if (mc != null && mc.mouseHandler != null) {
            if (open) {
                mc.mouseHandler.releaseMouse();
            } else if (mc.gui == null || mc.gui.screen() == null) {
                mc.mouseHandler.grabMouse();
            }
        }
    }

    private void updateOverlayMouse(Minecraft mc, boolean capture) {
        if (mc == null || mc.mouseHandler == null) {
            overlayMouseCaptured = false;
            return;
        }
        boolean inWorld = mc.level != null && mc.gui.screen() == null && mc.gui.overlay() == null;
        boolean captured = capture && inWorld && !marrowScreenOpen;
        if (mc.isWindowActive()) {
            if (captured && mc.mouseHandler.isMouseGrabbed()) {
                mc.mouseHandler.releaseMouse();
            } else if (!captured && overlayMouseCaptured && inWorld && !marrowScreenOpen) {
                mc.mouseHandler.grabMouse();
            }
        }
        overlayMouseCaptured = captured;
        runtime.hostFrame().putInt(HostAbi.HF_CURSOR_GRABBED, mc.mouseHandler.isMouseGrabbed() ? 1 : 0);
    }

    private void syncScreenOpenFlag(Minecraft mc) {
        OffHeapRegion frame = runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            boolean vanillaOpen = mc != null && mc.gui != null && mc.gui.screen() != null;
            frame.putInt(HostAbi.HF_MC_SCREEN_OPEN, (vanillaOpen || marrowScreenOpen) ? 1 : 0);
        }
    }

    /** Resolves a live {@link ServerLevel} for Marrow's compact integer dimension ID, or {@code null}. */
    public ServerLevel levelForDim(int dimId) {
        MinecraftServer srv = this.server;
        if (srv == null) {
            return null;
        }
        if (dimId == 0) return srv.overworld();
        if (dimId == -1) return srv.getLevel(Level.NETHER);
        if (dimId == 1) return srv.getLevel(Level.END);
        for (ServerLevel lvl : srv.getAllLevels()) {
            if (dimensionId(lvl) == dimId) {
                return lvl;
            }
        }
        return null;
    }

    /** Returns the runtime {@link BlockState} numeric ID for a namespaced block ID, or {@code 0} if unknown. */
    public static int blockStateIdForName(String id) {
        Identifier parsed = Identifier.tryParse(id);
        if (parsed == null || !BuiltInRegistries.BLOCK.containsKey(parsed)) {
            return 0;
        }
        return Block.getId(BuiltInRegistries.BLOCK.getValue(parsed).defaultBlockState());
    }

    /** Returns the canonical namespaced block ID for a runtime {@link BlockState} numeric ID. */
    public static String blockNameForStateId(int stateId) {
        BlockState state = Block.stateById(stateId);
        Identifier key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return key != null ? key.toString() : "minecraft:air";
    }

    private static int le32(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((b[i + 2] & 0xFF) << 16) | ((b[i + 3] & 0xFF) << 24);
    }

    private static long le64(byte[] b, int i) {
        return (le32(b, i) & 0xFFFF_FFFFL) | ((le32(b, i + 4) & 0xFFFF_FFFFL) << 32);
    }

    @Override
    public boolean onServerCommand(int opcode, int flags, byte[] payload, int offset, int length) {
        MinecraftServer srv = this.server;
        if (srv == null || payload == null || offset < 0 || length < 0 || offset > payload.length - length) {
            return false;
        }
        return switch (opcode) {
            case HostAbi.CMD_EXEC -> {
                String cmd = new String(payload, offset, length, java.nio.charset.StandardCharsets.UTF_8);
                if (cmd.isBlank()) {
                    yield true;
                }
                CommandSourceStack src = srv.createCommandSourceStack().withCallback((ok, result) -> {
                    if (!ok) {
                        runtime.diagnostics().warn("CMD_EXEC_FAIL", "Command failed (result=" + result + "): " + cmd);
                    }
                });
                srv.getCommands().performPrefixedCommand(src, cmd);
                yield true;
            }
            case HostAbi.CMD_CHAT -> {
                String msg = new String(payload, offset, length, java.nio.charset.StandardCharsets.UTF_8);
                srv.getPlayerList().broadcastSystemMessage(net.minecraft.network.chat.Component.literal(msg), false);
                yield true;
            }
            case HostAbi.CMD_SET_BLOCK -> {
                int dim;
                int x;
                int y;
                int z;
                int stateId;
                if (length == 20) {
                    dim = le32(payload, offset);
                    x = le32(payload, offset + 4);
                    y = le32(payload, offset + 8);
                    z = le32(payload, offset + 12);
                    stateId = le32(payload, offset + 16);
                } else if (length == 16) {
                    dim = 0;
                    x = le32(payload, offset);
                    y = le32(payload, offset + 4);
                    z = le32(payload, offset + 8);
                    stateId = le32(payload, offset + 12);
                } else {
                    yield false;
                }
                ServerLevel lvl = levelForDim(dim);
                if (lvl == null) {
                    yield false;
                }
                lvl.setBlock(new net.minecraft.core.BlockPos(x, y, z), Block.stateById(stateId), 3, 512);
                yield true;
            }
            case HostAbi.CMD_APPLY_DAMAGE -> {
                if (length < 24) {
                    yield false;
                }
                int targetId = le32(payload, offset);
                float amount = Float.intBitsToFloat(le32(payload, offset + 4));
                if (!Float.isFinite(amount) || amount <= 0.0f) {
                    yield true;
                }
                for (ServerLevel lvl : srv.getAllLevels()) {
                    Entity target = lvl.getEntity(targetId);
                    if (target instanceof LivingEntity living) {
                        living.hurtServer(lvl, lvl.damageSources().generic(), amount);
                        yield true;
                    }
                }
                yield false;
            }
            case HostAbi.CMD_TELEPORT -> {
                if (length < 40) {
                    yield false;
                }
                double x = Double.longBitsToDouble(le64(payload, offset));
                double y = Double.longBitsToDouble(le64(payload, offset + 8));
                double z = Double.longBitsToDouble(le64(payload, offset + 16));
                int dim = le32(payload, offset + 24);
                float yaw = Float.intBitsToFloat(le32(payload, offset + 28));
                float pitch = Float.intBitsToFloat(le32(payload, offset + 32));
                int playerId = le32(payload, offset + 36);
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                    yield false;
                }
                ServerLevel dst = levelForDim(dim);
                if (dst == null) {
                    yield false;
                }
                for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                    if (playerId == 0 || sp.getId() == playerId) {
                        yield sp.teleportTo(dst, x, y, z, java.util.Set.of(), yaw, pitch, false);
                    }
                }
                yield false;
            }
            case HostAbi.CMD_ENTITY_DESPAWN -> {
                if (length < 8) {
                    yield false;
                }
                int entityId = le32(payload, offset);
                for (ServerLevel lvl : srv.getAllLevels()) {
                    Entity target = lvl.getEntity(entityId);
                    if (target != null && !(target instanceof ServerPlayer)) {
                        target.discard();
                        yield true;
                    }
                }
                yield false;
            }
            case HostAbi.CMD_CHUNK_FORCE -> {
                if (length < HostAbi.CMD_CHUNK_FORCE_BYTES) {
                    yield false;
                }
                int dim = le32(payload, offset + HostAbi.CMD_CHUNK_FORCE_OFF_DIM);
                int cx = le32(payload, offset + HostAbi.CMD_CHUNK_FORCE_OFF_CX);
                int cz = le32(payload, offset + HostAbi.CMD_CHUNK_FORCE_OFF_CZ);
                boolean force = payload[offset + HostAbi.CMD_CHUNK_FORCE_OFF_FORCE] != 0;
                ServerLevel lvl = levelForDim(dim);
                if (lvl == null) {
                    yield false;
                }
                lvl.setChunkForced(cx, cz, force);
                yield true;
            }
            default -> false;
        };
    }

    /** Maps a {@link Level}'s dimension key to Marrow's compact integer dimension ID. */
    public static int dimensionId(Level level) {
        if (level == null) {
            return 0;
        }
        ResourceKey<Level> key = level.dimension();
        if (Level.OVERWORLD.equals(key)) {
            return 0;
        }
        if (Level.NETHER.equals(key)) {
            return -1;
        }
        if (Level.END.equals(key)) {
            return 1;
        }
        return key.identifier().toString().hashCode();
    }

    /** Registers a typed {@link MarrowBlock} and initializes its {@link BlockState} caches. */
    public MarrowBlock registerBlock(
        int defId,
        String id,
        BlockBehaviour.Properties props,
        boolean signalSource,
        VoxelShape outline,
        VoxelShape collision
    ) {
        ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, Identifier.parse(id));
        MarrowBlock block = new MarrowBlock(defId, props.setId(key), signalSource, outline, collision, runtime);
        Registry.register(BuiltInRegistries.BLOCK, key, block);
        for (BlockState state : block.getStateDefinition().getPossibleStates()) {
            state.initCache();
        }
        return block;
    }

    /** Registers a typed {@link MarrowItem}. */
    public MarrowItem registerItem(int defId, String id, Item.Properties props) {
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, Identifier.parse(id));
        MarrowItem item = new MarrowItem(defId, props.setId(key), runtime);
        return Registry.register(BuiltInRegistries.ITEM, key, item);
    }

    /** Registers a typed {@link MarrowBlockItem} paired with an already-registered {@link Block}. */
    public MarrowBlockItem registerBlockItem(int defId, String id, Block block, Item.Properties props) {
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, Identifier.parse(id));
        MarrowBlockItem item = new MarrowBlockItem(defId, block, props.setId(key).useBlockDescriptionPrefix());
        return Registry.register(BuiltInRegistries.ITEM, key, item);
    }

    // -----------------------------------------------------------------------
    // Static hook entrypoints called by Mc264Hooks
    // -----------------------------------------------------------------------

    private volatile boolean contentRegistered;

    /**
     * Registers all loaded {@code MCNT} blocks, block-items, and standalone items into
     * {@link BuiltInRegistries} before freeze. Idempotent across repeated calls.
     *
     * @return total number of newly registered block and item entries.
     */
    public synchronized int registerLoadedContent() {
        if (contentRegistered) {
            return 0;
        }
        contentRegistered = true;
        McntDefs.BlockDef[] blocks = runtime.blockDefs();
        ItemDef88[] items = runtime.itemDefs();
        java.util.HashMap<String, Block> byId = new java.util.HashMap<>(Math.max(16, blocks.length * 2));
        java.util.HashMap<Integer, Block> byDefId = new java.util.HashMap<>(Math.max(16, blocks.length * 2));
        int registered = 0;
        for (McntDefs.BlockDef bd : blocks) {
            Identifier parsed = Identifier.tryParse(bd.id());
            if (parsed == null) {
                runtime.diagnostics().warn("MCNT_BLOCK_ID", "Skipping invalid block ID: " + bd.id());
                continue;
            }
            if (BuiltInRegistries.BLOCK.containsKey(parsed)) {
                Block existing = BuiltInRegistries.BLOCK.getValue(parsed);
                byId.put(bd.id(), existing);
                byDefId.put(bd.defId(), existing);
                continue;
            }
            float hardness = Float.isFinite(bd.hardness()) ? bd.hardness() : 1.5f;
            float blastRes = Float.isFinite(bd.blastRes()) && bd.blastRes() >= 0.0f ? bd.blastRes() : Math.max(0.0f, hardness);
            BlockBehaviour.Properties props = BlockBehaviour.Properties.of().strength(hardness, blastRes);
            int light = Math.clamp(bd.lightLevel(), 0, 15);
            if (light > 0) {
                props.lightLevel(state -> light);
            }
            if ((bd.flags() & McntDefs.BLK_REQUIRES_TOOL) != 0) {
                props.requiresCorrectToolForDrops();
            }
            if ((bd.flags() & McntDefs.BLK_OPAQUE) == 0
                || bd.renderLayer() != McntDefs.RENDER_SOLID
                || (bd.flags() & McntDefs.BLK_SUB_BOX_SHAPE) != 0) {
                props.noOcclusion();
            }
            boolean signalSource = (bd.flags() & McntDefs.BLK_EMITS_REDSTONE) != 0;
            MarrowBlock blk = registerBlock(bd.defId(), bd.id(), props, signalSource, Shapes.block(), Shapes.block());
            byId.put(bd.id(), blk);
            byDefId.put(bd.defId(), blk);
            registered++;
        }
        for (ItemDef88 it : items) {
            Identifier parsed = Identifier.tryParse(it.id);
            if (parsed == null) {
                runtime.diagnostics().warn("MCNT_ITEM_ID", "Skipping invalid item ID: " + it.id);
                continue;
            }
            if (BuiltInRegistries.ITEM.containsKey(parsed)) {
                continue;
            }
            Item.Properties props = new Item.Properties();
            if (it.durability > 0) {
                props.durability(it.durability);
            } else {
                props.stacksTo(Math.clamp(it.maxStack <= 0 ? 64 : it.maxStack, 1, 99));
            }
            if ((it.flags & ItemDef88.ITEM_FIREPROOF) != 0) {
                props.fireResistant();
            }
            props.rarity(switch (it.rarity) {
                case ItemDef88.RARITY_UNCOMMON -> Rarity.UNCOMMON;
                case ItemDef88.RARITY_RARE -> Rarity.RARE;
                case ItemDef88.RARITY_EPIC -> Rarity.EPIC;
                default -> Rarity.COMMON;
            });
            Block paired = byId.get(it.id);
            if (paired == null && it.category == ItemDef88.ITEM_BLOCK_ITEM) {
                paired = byDefId.get(it.blockId);
            }
            if (paired != null) {
                registerBlockItem(it.defId, it.id, paired, props);
            } else {
                registerItem(it.defId, it.id, props);
            }
            registered++;
        }
        return registered;
    }

    public static void onBeforeRegistryFreeze() {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.runtime.ensureContentLoaded();
        ad.registerLoadedContent();
        if (ad.runtime.isDedicatedServer()) {
            ad.runtime.ensureServerInitialized();
        }
    }

    public static void onClientInit(Minecraft mc) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.client = mc;
        ad.runtime.setClientInstance(mc);
        if (ad.runtime.backend().isBound()) {
            ad.runtime.init();
        }
    }

    public static void onClientTick(Minecraft mc) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.client = mc;
        if (mc.level != null) {
            ad.runtime.setClientDimension(dimensionId(mc.level));
        }
        Window win = mc.getWindow();
        if (win != null) {
            int w = win.getWidth();
            int h = win.getHeight();
            ad.runtime.inputNormalizer().updateGlfwViewport(
                w, h, win.getScreenWidth(), win.getScreenHeight(), win.getGuiScale());
            if (w != ad.lastFbWidth || h != ad.lastFbHeight) {
                ad.lastFbWidth = w;
                ad.lastFbHeight = h;
                ad.runtime.onResize(mc, w, h);
            }
        }
        ad.syncScreenOpenFlag(mc);
        ad.runtime.hostFrame().putLong(
            HostAbi.HF_LOCAL_PLAYER_ENTITY, mc.player == null ? 0L : Integer.toUnsignedLong(mc.player.getId()));
        ad.runtime.onClientTick(mc, HostAbi.MC_26_4_1);
    }

    public static void onClientClose(Minecraft mc) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.worldBridge.close();
        ad.runtime.shutdown();
    }

    /** Applies composable additive camera impulses (shake, roll, FOV kick) to the extracted camera state. */
    public static void onCameraExtract(net.minecraft.client.renderer.state.level.CameraRenderState state) {
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.worldBridge.applyCameraOffset(state);
        }
    }

    public static void onFrameBegin() {
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.worldBridge.syncCamera(ad.client, ad.runtime.renderFrameSync());
            ad.runtime.onFrameBegin(ad.client);
        }
    }

    public static void onWorldPost() {
        Mc264Adapter ad = active;
        if (ad != null) {
            Minecraft mc = ad.client;
            ad.worldBridge.syncCamera(mc, ad.runtime.renderFrameSync());
            ad.runtime.flushRenderToHostFrame();
            int instOut = ad.runtime.dispatchIfActive(HostAbi.HOOK_WORLD_RENDER_INSTANCED);
            if (instOut != 0) {
                ad.runtime.syncClientOutputs(instOut);
            }
            ad.runtime.onWorldPost();
            ad.runtime.drainClientCommands();
            ad.worldBridge.flushWorldPost(mc, ad.runtime);
        }
    }

    public static void onFrameEnd() {
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.runtime.drainClientCommands();
            ad.worldBridge.flushPostGui(ad.client, ad.runtime);
            ad.runtime.onFrameEnd(ad.client);
        }
    }

    public static void onGuiExtract(Gui gui, boolean renderLevel, boolean resourcesLoaded) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        Minecraft mc = ad.client;
        int out = 0;
        if (renderLevel && resourcesLoaded && !gui.hud.isHidden()) {
            float pt = (mc != null && mc.getDeltaTracker() != null)
                ? mc.getDeltaTracker().getGameTimeDeltaPartialTick(false)
                : 0.0f;
            out = ad.runtime.onHud2d(gui, pt, HostAbi.MC_26_4_1);
        }
        if (out >= 0) {
            ad.updateOverlayMouse(mc, (out & HostAbi.OUT_UNGRAB_CURSOR) != 0);
        }
    }

    public static boolean onKeyPress(long window, int action, KeyEvent event) {
        Mc264Adapter ad = active;
        if (ad == null || event == null) {
            return false;
        }
        int wireKey = marrowKey(event.key());
        if (wireKey < 0) {
            return false;
        }
        InputDpiNormalizer input = ad.runtime.inputNormalizer();
        input.setKeyModsMask(marrowModifiers(event.modifiers()));
        int wireAction = action == InputConstants.REPEAT
            ? InputDpiNormalizer.KEY_ACTION_REPEAT
            : (action == InputConstants.PRESS
                ? InputDpiNormalizer.KEY_ACTION_PRESS
                : InputDpiNormalizer.KEY_ACTION_RELEASE);
        ad.runtime.pushClientEvent(HostAbi.EV_KEY, input.getKeyModsMask(), wireKey, wireAction, event.key());
        int out = ad.runtime.dispatchIfActive(HostAbi.HOOK_INPUT);
        ad.runtime.syncClientOutputs(out);
        ad.runtime.drainClientCommands();
        return (out & HostAbi.OUT_CANCEL_EVENT) != 0
            || (ad.overlayMouseCaptured && wireKey == InputDpiNormalizer.KEY_ESCAPE);
    }

    // Minecraft 26.4.1 reports SDL scancodes. The Marrow input ABI uses GLFW key codes.
    private static int marrowKey(int scancode) {
        if (scancode >= InputConstants.KEY_A && scancode <= InputConstants.KEY_Z) {
            return 'A' + scancode - InputConstants.KEY_A;
        }
        if (scancode >= InputConstants.KEY_1 && scancode <= InputConstants.KEY_9) {
            return '1' + scancode - InputConstants.KEY_1;
        }
        if (scancode >= InputConstants.KEY_F1 && scancode <= InputConstants.KEY_F12) {
            return 290 + scancode - InputConstants.KEY_F1;
        }
        if (scancode >= InputConstants.KEY_F13 && scancode <= InputConstants.KEY_F24) {
            return 302 + scancode - InputConstants.KEY_F13;
        }
        if (scancode >= InputConstants.KEY_NUMPAD1 && scancode <= InputConstants.KEY_NUMPAD9) {
            return 321 + scancode - InputConstants.KEY_NUMPAD1;
        }
        return switch (scancode) {
            case InputConstants.KEY_0 -> '0';
            case InputConstants.KEY_SPACE -> ' ';
            case InputConstants.KEY_APOSTROPHE -> 39;
            case InputConstants.KEY_COMMA -> ',';
            case InputConstants.KEY_MINUS -> '-';
            case InputConstants.KEY_PERIOD -> '.';
            case InputConstants.KEY_SLASH -> '/';
            case InputConstants.KEY_SEMICOLON -> ';';
            case InputConstants.KEY_EQUALS -> '=';
            case InputConstants.KEY_LBRACKET -> '[';
            case InputConstants.KEY_BACKSLASH -> 92;
            case InputConstants.KEY_RBRACKET -> ']';
            case InputConstants.KEY_GRAVE -> 96;
            case InputConstants.KEY_ESCAPE -> InputDpiNormalizer.KEY_ESCAPE;
            case InputConstants.KEY_RETURN -> 257;
            case InputConstants.KEY_TAB -> 258;
            case InputConstants.KEY_BACKSPACE -> 259;
            case InputConstants.KEY_INSERT -> 260;
            case InputConstants.KEY_DELETE -> 261;
            case InputConstants.KEY_RIGHT -> 262;
            case InputConstants.KEY_LEFT -> 263;
            case InputConstants.KEY_DOWN -> 264;
            case InputConstants.KEY_UP -> 265;
            case InputConstants.KEY_PAGEUP -> 266;
            case InputConstants.KEY_PAGEDOWN -> 267;
            case InputConstants.KEY_HOME -> 268;
            case InputConstants.KEY_END -> 269;
            case InputConstants.KEY_CAPSLOCK -> 280;
            case InputConstants.KEY_SCROLLLOCK -> 281;
            case InputConstants.KEY_NUMLOCK -> 282;
            case InputConstants.KEY_PRINTSCREEN -> 283;
            case InputConstants.KEY_PAUSE -> 284;
            case InputConstants.KEY_NUMPAD0 -> 320;
            case InputConstants.KEY_ADD -> 334;
            case InputConstants.KEY_MULTIPLY -> 332;
            case InputConstants.KEY_NUMPADENTER -> 335;
            case InputConstants.KEY_NUMPADEQUALS -> 336;
            case InputConstants.KEY_LSHIFT -> 340;
            case InputConstants.KEY_LCONTROL -> 341;
            case InputConstants.KEY_LALT -> 342;
            case InputConstants.KEY_LGUI -> 343;
            case InputConstants.KEY_RSHIFT -> 344;
            case InputConstants.KEY_RCONTROL -> 345;
            case InputConstants.KEY_RALT -> 346;
            case InputConstants.KEY_RGUI -> 347;
            default -> -1;
        };
    }

    private static int marrowModifiers(int mods) {
        return InputDpiNormalizer.packKeyMods(
            (mods & InputConstants.MOD_SHIFT) != 0,
            (mods & InputConstants.MOD_CONTROL) != 0,
            (mods & InputConstants.MOD_ALT) != 0,
            (mods & InputConstants.MOD_SUPER) != 0);
    }

    public static boolean onCharTyped(long window, CharacterEvent event) {
        Mc264Adapter ad = active;
        if (ad == null || event == null) {
            return false;
        }
        ad.runtime.pushClientEvent(HostAbi.EV_CHAR, 0, event.codepoint(), 0, 0);
        return false;
    }

    public static boolean onMouseButton(long window, MouseButtonInfo info, int action) {
        Mc264Adapter ad = active;
        if (ad == null || info == null) {
            return false;
        }
        int button = switch (info.button()) {
            case InputConstants.MOUSE_BUTTON_LEFT -> 0;
            case InputConstants.MOUSE_BUTTON_RIGHT -> 1;
            case InputConstants.MOUSE_BUTTON_MIDDLE -> 2;
            default -> info.button() - 1;
        };
        if (button < 0 || button >= Integer.SIZE) {
            return false;
        }
        int buttonMask = 1 << button;
        ad.mouseButtons = action == InputConstants.RELEASE
            ? ad.mouseButtons & ~buttonMask : ad.mouseButtons | buttonMask;
        ad.runtime.hostFrame().putInt(HostAbi.HF_MOUSE_BUTTONS, ad.mouseButtons);
        ad.runtime.pushClientEvent(HostAbi.EV_MOUSE_BTN, marrowModifiers(info.modifiers()), button, action, 0);
        return ad.overlayMouseCaptured;
    }

    public static boolean onMouseScroll(long window, double dx, double dy) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return false;
        }
        ad.runtime.pushClientEvent(
            HostAbi.EV_SCROLL, 0, Float.floatToRawIntBits((float) dx), Float.floatToRawIntBits((float) dy), 0);
        return ad.overlayMouseCaptured;
    }

    public static void onMouseMove(long window, double x, double y, double dx, double dy) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.runtime.inputNormalizer().updateGlfwMouse(x, y);
    }

    public static void onServerLoadLevel(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.server = srv;
        Path worldDir = srv.getWorldPath(LevelResource.ROOT);
        ad.runtime.onWorldLoad(worldDir);
    }

    /**
     * Resolves vanilla and modded block IDs at {@code positions} in {@code level} and publishes
     * them into the agent's {@code GET /state} snapshot via {@code agent.world_probe_json}.
     */
    public boolean publishWorldProbe(ServerLevel level, java.util.List<net.minecraft.core.BlockPos> positions) {
        if (level == null || positions == null) {
            return false;
        }
        StringBuilder sb = new StringBuilder(64 + positions.size() * 64);
        sb.append("{\"blocks\":[");
        for (int i = 0; i < positions.size(); i++) {
            net.minecraft.core.BlockPos p = positions.get(i);
            if (i > 0) {
                sb.append(',');
            }
            BlockState st = level.getBlockState(p);
            Identifier key = BuiltInRegistries.BLOCK.getKey(st.getBlock());
            sb.append("{\"pos\":[")
              .append(p.getX()).append(',').append(p.getY()).append(',').append(p.getZ())
              .append("],\"block\":\"")
              .append(key != null ? key.toString() : "minecraft:air")
              .append("\"}");
        }
        sb.append("]}");
        return runtime.setConfig("agent.world_probe_json", sb.toString()) == 0;
    }

    public static void onServerTick(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.server = srv;
        ad.runtime.onServerTick(srv);
    }

    public static void onServerSave(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.runtime.onWorldSave(srv.getWorldPath(LevelResource.ROOT));
    }

    public static void onServerStop(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.runtime.onWorldSave(srv != null ? srv.getWorldPath(LevelResource.ROOT) : null);
        ad.runtime.onServerStop();
        ad.server = null;
    }

    public static boolean onCommand(CommandSourceStack source, String command) {
        Mc264Adapter ad = active;
        if (ad == null || command == null) {
            return false;
        }
        Entity entity = source != null ? source.getEntity() : null;
        return ad.runtime.dispatchCommandExec(entity != null ? entity.getId() : 0L, command);
    }

    public static boolean onLivingHurt(LivingEntity victim, ServerLevel level, DamageSource source, float amount) {
        Mc264Adapter ad = active;
        if (ad == null || victim == null) {
            return false;
        }
        Entity attacker = source != null ? source.getEntity() : null;
        return ad.runtime.dispatchCombatDamage(
            attacker != null ? attacker.getId() : 0L,
            victim.getId(),
            0L,
            amount,
            0
        );
    }

    public static boolean onServerCustomPayload(
        ServerCommonPacketListenerImpl listener,
        ServerboundCustomPayloadPacket packet
    ) {
        Mc264Adapter ad = active;
        if (ad == null || packet == null || !(packet.payload() instanceof MarrowPayload mp)) {
            return false;
        }
        String channel = mp.type().id().toString();
        byte[] data = mp.data();
        if (VersionPolicy.HANDSHAKE_CHANNEL.equals(channel)) {
            VersionPolicy.Handshake hs = VersionPolicy.decodeHandshake(data);
            VersionPolicy.Verdict v = VersionPolicy.verifyHandshake(
                ad.runtime.mcVersion(), ad.runtime.requiredPackHash(), hs
            );
            if (!v.ok()) {
                ad.runtime.diagnostics().warn(v.code(), v.message());
                if (listener != null) {
                    listener.disconnect(net.minecraft.network.chat.Component.literal(v.message()));
                }
            }
            return true;
        }
        long senderId = listener instanceof ServerGamePacketListenerImpl game ? game.player.getId() : 0L;
        ad.runtime.pushNetC2s(senderId, channel, data, 0, data.length);
        return true;
    }

    /**
     * Appends {@link MarrowPayload} codecs for {@link McntDefs#DEFAULT_CHANNELS} (including
     * {@code marrow:handshake}) to vanilla's custom-payload {@code StreamCodec} tables.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static net.minecraft.network.codec.StreamCodec wrapPayloadCodec(
        net.minecraft.network.protocol.common.custom.CustomPacketPayload.FallbackProvider fallback,
        java.util.List types
    ) {
        java.util.ArrayList merged = new java.util.ArrayList(types);
        for (String ch : McntDefs.DEFAULT_CHANNELS) {
            net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<MarrowPayload> t =
                MarrowPayload.typeFor(ch);
            merged.add(new net.minecraft.network.protocol.common.custom.CustomPacketPayload.TypeAndCodec<>(
                t, MarrowPayload.codecFor(t)
            ));
        }
        return net.minecraft.network.protocol.common.custom.CustomPacketPayload.codec(fallback, merged);
    }

    public static boolean onClientCustomPayload(
        ClientCommonPacketListenerImpl listener,
        ClientboundCustomPayloadPacket packet
    ) {
        Mc264Adapter ad = active;
        if (ad == null || packet == null || !(packet.payload() instanceof MarrowPayload mp)) {
            return false;
        }
        String channel = mp.type().id().toString();
        byte[] data = mp.data();
        if (VersionPolicy.HANDSHAKE_CHANNEL.equals(channel)) {
            VersionPolicy.Handshake srvHs = VersionPolicy.decodeHandshake(data);
            if (srvHs != null) {
                VersionPolicy.Verdict v = VersionPolicy.verifyHandshake(
                    srvHs.netAbi(), srvHs.mcCode(), srvHs.requiredPackHash(),
                    new VersionPolicy.Handshake(
                        VersionPolicy.NET_ABI_VERSION,
                        ad.runtime.mcVersion(),
                        VersionPolicy.BMOD_ABI_VERSION,
                        ad.runtime.requiredPackHash()
                    )
                );
                if (!v.ok()) {
                    ad.runtime.diagnostics().warn(v.code(), v.message());
                }
            }
            if (listener != null) {
                byte[] reply = VersionPolicy.encodeHandshake(ad.runtime.mcVersion(), ad.runtime.requiredPackHash());
                listener.send(new ServerboundCustomPayloadPacket(
                    new MarrowPayload(MarrowPayload.typeFor(VersionPolicy.HANDSHAKE_CHANNEL), reply)
                ));
            }
            return true;
        }
        ad.runtime.pushNetS2c(channel, data, 0, data.length);
        return true;
    }

    public static void onPlayerJoin(ServerPlayer player) {
        Mc264Adapter ad = active;
        if (ad == null || player == null) {
            return;
        }
        if (ad.runtime.isDedicatedServer()) {
            ad.runtime.ensureServerInitialized();
        }
        if (player.connection != null) {
            byte[] frame = VersionPolicy.encodeHandshake(ad.runtime.mcVersion(), ad.runtime.requiredPackHash());
            player.connection.send(new ClientboundCustomPayloadPacket(
                new MarrowPayload(MarrowPayload.typeFor(VersionPolicy.HANDSHAKE_CHANNEL), frame)
            ));
        }
        ad.pushPlayerEvent(HostAbi.EV_PLAYER_JOIN, player);
        ad.runtime.dispatchIfActive(HostAbi.HOOK_PLAYER_JOIN);
    }

    public static void onPlayerLeave(ServerPlayer player) {
        Mc264Adapter ad = active;
        if (ad == null || player == null) {
            return;
        }
        ad.pushPlayerEvent(HostAbi.EV_PLAYER_LEAVE, player);
        ad.runtime.dispatchIfActive(HostAbi.HOOK_PLAYER_LEAVE);
    }

    private void pushPlayerEvent(int kind, ServerPlayer player) {
        long entityId = Integer.toUnsignedLong(player.getId());
        int dim = dimensionId(player.level());
        byte[] rec = new byte[(int) HostAbi.EVENT_RECORD_BYTES];
        HostCoreRuntime.encodeEventRecord(rec, 0, kind, 0, (int) entityId, (int) (entityId >>> 32), dim);
        DualSpscRing.DualDomainRings r = runtime.rings();
        if (r == null || r.serverEvent == null || !r.serverEvent.tryPush(rec, 0, rec.length)) {
            HostDiagRing diag = runtime.diagnostics();
            if (diag != null) {
                diag.warn("AD264_SERVER_EVENT_FULL", "Dropped server event kind=" + kind);
            }
        }
    }
}

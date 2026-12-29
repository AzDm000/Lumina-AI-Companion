package com.lumina.agent;

import com.mojang.authlib.GameProfile;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.Vec3;

import java.util.Set;

/**
 * Server-side virtual ServerPlayer representing Deepseek (DaFeiYu Winter).
 * - Keeps minecraft:scale at 1.0 so the 1-block-tall Figura visual model is untouched.
 * - Overrides logical hitbox dimensions to 0.6w x 0.9h (half of normal player height) and disables crawling.
 */
public final class AgentPlayer extends ServerPlayer {
    private final FakeClientConnection fakeConnection;
    private final AgentController controller;
    private int respawnTimer = -1;
    private Entity lastKiller = null;

    // Virtual-Client Packet Loopback Buffers (mirrors ClientPacketListener.handleSetEntityMotion & handleExplosion!)
    @org.jetbrains.annotations.Nullable private Vec3 pendingClientMotion = null;
    @org.jetbrains.annotations.Nullable private Vec3 pendingExplosionImpulse = null;
    private boolean applyingLoopedMotion = false;

    public AgentPlayer(MinecraftServer server, ServerLevel level, GameProfile profile, FakeClientConnection fakeConnection) {
        super(server, level, profile, ClientInformation.createDefault());
        this.fakeConnection = fakeConnection;
        this.controller = new AgentController(this);
        this.setClientLoaded(true);
        this.refreshDimensions();
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        // Never allow stale playerdata NBT to spawn Deepseek with 0 HP / death-tilt animation on clients
        if (this.getHealth() <= 0.0f) {
            this.setHealth(this.getMaxHealth());
        }
        this.deathTime = 0;
        this.hurtTime = 0;
    }

    @Override
    public boolean hasClientLoaded() {
        // MC 1.21.4 makes ServerPlayer invulnerable until client sends PlayerLoadedPacket;
        // virtual server-side AgentPlayer is always loaded so mobs/players can deal normal damage.
        return true;
    }

    @Override
    public boolean isControlledByClient() {
        // Driven by server-side AI rather than remote client movement packets;
        // returning false ensures Entity.move() executes checkFallDamage() natively (real fallDistance & fall damage!).
        return false;
    }

    @Override
    public boolean isChangingDimension() {
        // Vanilla keeps isChangingDimension=true after cross-dimension /tp until a remote client acks teleport;
        // virtual server-side AgentPlayer has no client ack, so always return false to prevent permanent invulnerability!
        return false;
    }

    public FakeClientConnection getFakeConnection() {
        return this.fakeConnection;
    }

    public AgentController getController() {
        return this.controller;
    }

    public boolean isApplyingLoopedMotion() {
        return this.applyingLoopedMotion;
    }

    /**
     * Loops back ClientboundSetEntityMotionPacket sent by vanilla Player.attack() / knockback / punches
     * (which explicitly reverts server-side deltaMovement right after calling connection.send!).
     */
    public void enqueueClientMotionPacket(Vec3 velocity) {
        if (this.applyingLoopedMotion || velocity == null) return;
        this.pendingClientMotion = velocity;
    }

    /** Loops back ClientboundExplodePacket playerKnockback (TNT, Creeper, Wind Charge, End Crystal). */
    public void enqueueClientImpulseAdd(Vec3 impulse) {
        if (impulse == null) return;
        this.pendingExplosionImpulse = this.pendingExplosionImpulse == null
            ? impulse
            : this.pendingExplosionImpulse.add(impulse);
    }

    /** Loops back ClientboundPlayerPositionPacket (/tp, /fish tp, Ender Pearl, Portals, plugins). */
    public void onServerTeleportPacket() {
        this.pendingClientMotion = null;
        this.pendingExplosionImpulse = null;
        BridgeServer.bumpLifeEpoch("server_teleport");
        this.controller.onAuthoritativeServerTeleport();
    }

    @Override
    public EntityDimensions getDefaultDimensions(Pose pose) {
        AgentConfig cfg = AgentConfig.get();
        if (pose == Pose.SLEEPING) {
            return super.getDefaultDimensions(pose);
        }
        return EntityDimensions.scalable(cfg.hitboxWidth, cfg.hitboxHeight).withEyeHeight(cfg.eyeHeight);
    }

    @Override
    public void aiStep() {
        // Mirror vanilla client LocalPlayer.aiStep(): holding Shift in water triggers goDownInWater() (-0.04/tick).
        // Server-side ServerPlayer lacks LocalPlayer's input hook, causing vertical diving asymmetry.
        if (this.isShiftKeyDown() && this.isAffectedByFluids() && this.isInWater() && !this.onClimbable()) {
            this.goDownInWater();
        }
        super.aiStep();
    }

    @Override
    protected void updatePlayerPose() {
        // Allow native Pose.SWIMMING in water (for high-speed sprint-swimming & pitch-guided 3D diving)
        // and Pose.SPIN_ATTACK (for Riptide), while still preventing dry-land 1-block auto-crawling.
        if (this.isSleeping()) {
            this.setPose(Pose.SLEEPING);
        } else if (this.isFallFlying()) {
            this.setPose(Pose.FALL_FLYING);
        } else if (this.isAutoSpinAttack()) {
            this.setPose(Pose.SPIN_ATTACK);
        } else if (this.isInWater() && this.isSprinting()) {
            this.setPose(Pose.SWIMMING);
        } else if (this.isCrouching()) {
            this.setPose(Pose.CROUCHING);
        } else {
            this.setPose(Pose.STANDING);
        }
    }

    @Override
    public void tick() {
        if (this.isDeadOrDying()) {
            if (this.respawnTimer < 0) {
                this.respawnTimer = 40; // Respawn after 2s
            } else if (--this.respawnTimer == 0) {
                this.respawnTimer = -1;
                AgentLifecycleManager.respawnAgent(this.getServer(), this.lastKiller);
                this.lastKiller = null;
                return;
            }
            super.tick();
            return;
        }

        // Apply any virtual-client looped knockback / explosion packets BEFORE running local AI & physics!
        if (this.pendingClientMotion != null || this.pendingExplosionImpulse != null) {
            this.applyingLoopedMotion = true;
            try {
                Vec3 nextVel = this.pendingClientMotion != null ? this.pendingClientMotion : this.getDeltaMovement();
                if (this.pendingExplosionImpulse != null) {
                    nextVel = nextVel.add(this.pendingExplosionImpulse);
                }
                this.pendingClientMotion = null;
                this.pendingExplosionImpulse = null;
                this.setDeltaMovement(nextVel);
                this.hasImpulse = true;
                this.hurtMarked = false; // Prevent recursive ServerEntity broadcast loop
            } finally {
                this.applyingLoopedMotion = false;
            }
        }

        // Run local reflex & motion controller before physics
        this.controller.tick();

        // Standard server player tick + living entity movement/physics
        super.tick();
        this.doTick();
    }

    @Override
    public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
        boolean hurt = super.hurtServer(level, source, amount);
        if (hurt) {
            Entity attacker = source.getEntity();
            String msgId = source.getMsgId();
            PlayerSabotageTracker.WorldEdit indirectCulprit = null;
            if (attacker == null) {
                indirectCulprit = PlayerSabotageTracker.findIndirectCulprit(this, msgId);
                if (indirectCulprit != null) {
                    this.controller.registerIndirectThreat(indirectCulprit.playerUuid());
                }
            }
            boolean shouldNotifyBrain = !this.isDeadOrDying()
                && (this.controller.onDamaged(attacker, msgId, amount) || indirectCulprit != null);
            if (shouldNotifyBrain) {
                BridgeServer.emitDamageEvent(this, attacker, msgId, amount, indirectCulprit);
            }
        }
        return hurt;
    }

    @Override
    public void die(DamageSource source) {
        super.die(source);
        this.lastKiller = source.getEntity();
        BridgeServer.bumpLifeEpoch("died");
        this.controller.stopAll("died");
        BridgeServer.emitDeathEvent(this, source.getMsgId(), source.getEntity());
    }

    /**
     * True in-place respawn without disconnecting/reconnecting from PlayerList.
     * Eliminates "left/joined the game" spam and preserves EasyAuth & LuminaModels state cleanly.
     * Forces ChunkMap untrack+retrack on same-dimension respawn so remote clients destroy the old
     * deathTime=20 tilted entity and spawn a fresh standing entity immediately.
     */
    public void performInPlaceRespawn(ServerLevel targetLevel, double x, double y, double z) {
        ServerLevel oldLevel = this.serverLevel();
        boolean sameLevel = (oldLevel == targetLevel);

        if (sameLevel) {
            oldLevel.getChunkSource().removeEntity(this);
        }

        this.dead = false;
        this.deathTime = 0;
        this.hurtTime = 0;
        this.unsetRemoved();
        this.setHealth(this.getMaxHealth());
        this.getFoodData().setFoodLevel(20);
        this.getFoodData().setSaturation(5.0f);
        this.setAirSupply(this.getMaxAirSupply());
        this.clearFire();
        this.removeAllEffects();
        this.resetFallDistance();
        this.setDeltaMovement(Vec3.ZERO);
        this.setPose(Pose.STANDING);
        this.teleportTo(targetLevel, x, y, z, Set.of(), this.getYRot(), 0.0f, true);
        this.refreshDimensions();
        this.controller.resetIdleAnchor();

        if (sameLevel) {
            targetLevel.getChunkSource().addEntity(this);
        }
    }
}

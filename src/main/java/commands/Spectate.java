package commands;

import com.mojang.datafixers.util.Pair;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scoreboard.Team;
import org.jspecify.annotations.NonNull;
import plugin.TASUtils;
import plugin.FakePlayerManager;
import plugin.ScriptWatchers;
import plugin.SpectatorSync;
import plugin.mcTASLang;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

public class Spectate implements CommandExecutor {

	private static class SpectatorState {
		Vec3 prevFakePosition;
		float[] lastSentRotation;
		volatile Vec3 lastKnownClientPosition;
		int snapCooldown;
		final Set<Player> hiddenFakePlayers = new HashSet<>();
	}

	// Teleport id for our snaps; the client confirms it. Was the entity id: once the player's own teleport count reached
	// it, a confirm with nothing pending got them kicked ("Invalid move player packet received"). The server's counter
	// wraps before MAX_VALUE, so this one never matches a real teleport.
	private static final int SNAP_TELEPORT_ID = Integer.MAX_VALUE;

	// Maps a real Player to the fake Player they are spectating
	private static final Map<Player, Player> spectatorMap = new HashMap<>();

	// Per-spectator sync state. ConcurrentHashMap so netty thread can read it
	private static final ConcurrentHashMap<Player, SpectatorState> spectatorStates = new ConcurrentHashMap<>();

	// Maps a fake Player to the Player(s) that are spectating them
	private static final Map<Player, Set<Player>> reverseSpectatorMap = new HashMap<>();

	private static BukkitRunnable spectatorSyncTask;

	public boolean onCommand(@NonNull CommandSender sender, @NonNull Command cmd, @NonNull String label, String @NonNull [] args) {
		if(!(sender instanceof Player p)) {
			sender.sendMessage(TASUtils.msg("Only players can run this"));
			return true;
		}

		if(cmd.getName().equalsIgnoreCase("spectate")) {
			if(args.length < 1) {
				p.sendMessage(TASUtils.msg("<red>Please specify a class to spectate"));
				return true;
			}

			Map<String, Player> fakePlayers = FakePlayerManager.getFakePlayers();
			if(fakePlayers.isEmpty()) {
				p.sendMessage(TASUtils.msg("<red>No classes to spectate!  Try running /setup first"));
				return true;
			}

			Player fakePlayer = FakePlayerManager.getFake(args[0]);
			if(fakePlayer == null) {
				p.sendMessage(TASUtils.msg("<red>Invalid class specified"));
				return true;
			}

			if(spectatorMap.containsKey(p)) {
				p.sendMessage(TASUtils.msg("<red>You are already spectating a class.  Use /unspectate first"));
				return true;
			}

			spectatorMap.put(p, fakePlayer);
			reverseSpectatorMap.computeIfAbsent(fakePlayer, k -> new HashSet<>()).add(p);
			spectatorStates.put(p, new SpectatorState());

			SpectatorSync.backup(p);
			p.addScoreboardTag(TASUtils.WATCHING_TAG);
			nms.SpectatorPacketInterceptor.install(p);
			// Not in the fakes' world: Paper's swing ray trace hits any entity the swinger can see, and the watcher
			// stands inside a fake, so a fake's air left-click never became LEFT_CLICK_AIR.
			for(Player fake : FakePlayerManager.getFakePlayers().values()) fake.hidePlayer(mcTASLang.getInstance(), p);

			Location fakeLocation = fakePlayer.getLocation();
			p.teleport(fakeLocation, PlayerTeleportEvent.TeleportCause.PLUGIN);

			preventPlayerCollision(p, fakePlayer);

			SpectatorSync.syncInventory(fakePlayer);
			((CraftPlayer) p).getHandle().connection.send(new ClientboundSetHeldSlotPacket(fakePlayer.getInventory().getHeldItemSlot()));
			SpectatorSync.showOpenScreen(fakePlayer, p);
			SpectatorSync.showHud(fakePlayer, p);
			TASUtils.scheduleTask(() -> hideFakePlayerFromSpectator(p, fakePlayer), 1);

			if(spectatorSyncTask == null) {
				startSpectatorSync();
			}

			p.sendMessage(TASUtils.msg("You are now spectating " + fakePlayer.getName()));
			return true;
		} else if(cmd.getName().equalsIgnoreCase("unspectate")) {
			if(spectatorMap.containsKey(p)) {
				removeSpectator(p);
				p.sendMessage(TASUtils.msg("You are no longer spectating a class"));
				return true;
			}
			p.sendMessage(TASUtils.msg("<red>You are not spectating a class"));
			return true;
		}
		return true;
	}

	public static void removeSpectator(Player p) {
		SpectatorState state = spectatorStates.remove(p);
		Player fakePlayer = spectatorMap.remove(p);

		if(fakePlayer != null) {
			Set<Player> spectators = reverseSpectatorMap.get(fakePlayer);
			if(spectators != null) {
				spectators.remove(p);
				if(spectators.isEmpty()) reverseSpectatorMap.remove(fakePlayer);
			}
			showFakePlayerToSpectator(p, fakePlayer);
			SpectatorSync.hideOpenScreen(fakePlayer, p);
		}

		if(state != null) {
			for(Player hiddenFake : state.hiddenFakePlayers) {
				showFakePlayerToSpectator(p, hiddenFake);
			}
		}

		for(Player fake : FakePlayerManager.getFakePlayers().values()) fake.showPlayer(mcTASLang.getInstance(), p);
		SpectatorSync.restoreAndRemove(p);
		if(!ScriptWatchers.holds(p)) p.removeScoreboardTag(TASUtils.WATCHING_TAG);
		nms.SpectatorPacketInterceptor.uninstall(p);
		SpectatorSync.restoreHud(p);
		restorePlayerCollision(p);
	}

	public static Set<Player> getSpectatingPlayers(Player player) {
		return reverseSpectatorMap.getOrDefault(player, new HashSet<>());
	}

	/** True if spectating a fake player: their position mirrors the fake's and isn't their own presence. */
	public static boolean isSpectating(Player player) {
		return spectatorMap.containsKey(player);
	}

	public static void updateLastSentRotation(Player spectator, float yaw, float pitch) {
		SpectatorState state = spectatorStates.get(spectator);
		if(state != null) state.lastSentRotation = new float[]{yaw, pitch};
	}

	public static void updateClientPosition(Player spectator, double x, double y, double z) {
		SpectatorState state = spectatorStates.get(spectator);
		if(state != null) state.lastKnownClientPosition = new Vec3(x, y, z);
	}

	public static void snapSpectatorsToFake(Player fakePlayer) {
		Set<Player> spectators = getSpectatingPlayers(fakePlayer);
		if(spectators.isEmpty() || !(fakePlayer instanceof CraftPlayer craftFake)) return;
		ServerPlayer nmsFake = craftFake.getHandle();
		for(Player spectator : spectators) {
			if(!(spectator instanceof CraftPlayer craftSpectator)) continue;
			SpectatorState state = spectatorStates.get(spectator);
			if(state == null) continue;
			ServerPlayer nmsSpectator = craftSpectator.getHandle();
			nmsSpectator.connection.send(new ClientboundPlayerPositionPacket(SNAP_TELEPORT_ID, PositionMoveRotation.of(nmsFake), Set.of()));
			nmsSpectator.absSnapTo(nmsFake.getX(), nmsFake.getY(), nmsFake.getZ(), nmsFake.getYRot(), nmsFake.getXRot());
			state.prevFakePosition = nmsFake.position();
			state.lastKnownClientPosition = nmsFake.position();
			state.lastSentRotation = new float[]{nmsFake.getYRot(), nmsFake.getXRot()};
			state.snapCooldown = 1;
		}
	}

	public static Map<Player, Player> getSpectatorMap() {
		return spectatorMap;
	}

	public static Map<Player, Set<Player>> getReverseSpectatorMap() {
		return reverseSpectatorMap;
	}

	public static void preventPlayerCollision(Player realPlayer, Player fakePlayer) {
		// M7's team (plugin/PlayerCollision), on the main scoreboard.
		Team noCollision = Bukkit.getScoreboardManager().getMainScoreboard().getTeam("nocollision");
		if(noCollision != null) {
			noCollision.addEntry(realPlayer.getName());
			noCollision.addEntry(fakePlayer.getName());
		}
		realPlayer.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, -1, 0, true, false));
		realPlayer.setCollidable(false);
		if(realPlayer instanceof CraftPlayer craftPlayer) {
			craftPlayer.getHandle().noPhysics = true;
		}
	}

	private static void restorePlayerCollision(Player player) {
		// Not removed from no-collision team: real players stay in it all session (added on join). The team rule,
		// not setCollidable, is what stops player-vs-player pushing.
		player.setCollidable(true);
		player.removePotionEffect(PotionEffectType.INVISIBILITY);
		if(player instanceof CraftPlayer craftPlayer) {
			craftPlayer.getHandle().setNoGravity(false);
			craftPlayer.getHandle().noPhysics = false;
		}
	}

	public static void hideFakePlayerFromSpectator(Player spectator, Player fakePlayer) {
		if(spectator instanceof CraftPlayer craftSpectator && fakePlayer instanceof CraftPlayer craftFake) {
			ServerPlayer nmsSpectator = craftSpectator.getHandle();
			ServerPlayer nmsFake = craftFake.getHandle();
			nmsSpectator.connection.send(new ClientboundRemoveEntitiesPacket(nmsFake.getId()));
		}
	}

	private static void showFakePlayerToSpectator(Player spectator, Player fakePlayer) {
		if(spectator instanceof CraftPlayer craftSpectator && fakePlayer instanceof CraftPlayer craftFake) {
			ServerPlayer nmsSpectator = craftSpectator.getHandle();
			ServerPlayer nmsFake = craftFake.getHandle();

			ServerEntity entry = new ServerEntity(nmsFake.level(), nmsFake, UpdateInterval.NEVER, false, new ServerEntity.Synchronizer() {
				@Override public void sendToTrackingPlayers(@NonNull Packet<? super ClientGamePacketListener> packet) {}
				@Override public void sendToTrackingPlayersAndSelf(@NonNull Packet<? super ClientGamePacketListener> packet) {}
				@Override public void sendToTrackingPlayersFiltered(@NonNull Packet<? super ClientGamePacketListener> packet, @NonNull Predicate<ServerPlayer> filter) {}
				// 26.2: ServerEntity.Synchronizer dropped sendToTrackingPlayersFilteredAndSelf.
			}, new HashSet<>());
			nmsSpectator.connection.send(new ClientboundAddEntityPacket(nmsFake, entry));
			nmsSpectator.connection.send(new ClientboundSetEntityDataPacket(nmsFake.getId(), nmsFake.getEntityData().getNonDefaultValues()));

			PlayerInventory inventory = fakePlayer.getInventory();
			nmsSpectator.connection.send(new ClientboundSetEquipmentPacket(nmsFake.getId(), List.of(
				Pair.of(EquipmentSlot.HEAD,     CraftItemStack.asNMSCopy(inventory.getHelmet())),
				Pair.of(EquipmentSlot.CHEST,    CraftItemStack.asNMSCopy(inventory.getChestplate())),
				Pair.of(EquipmentSlot.LEGS,     CraftItemStack.asNMSCopy(inventory.getLeggings())),
				Pair.of(EquipmentSlot.FEET,     CraftItemStack.asNMSCopy(inventory.getBoots())),
				Pair.of(EquipmentSlot.MAINHAND, CraftItemStack.asNMSCopy(inventory.getItemInMainHand())),
				Pair.of(EquipmentSlot.OFFHAND,  CraftItemStack.asNMSCopy(inventory.getItemInOffHand()))
			)));
		}
	}

	public static void startSpectatorSync() {
		if(!mcTASLang.getInstance().isEnabled()) return;
		if(spectatorSyncTask != null) {
			spectatorSyncTask.cancel();
		}

		spectatorSyncTask = new BukkitRunnable() {
			@Override
			public void run() {
				for(Map.Entry<Player, Player> entry : spectatorMap.entrySet()) {
					Player spectator = entry.getKey();
					Player fakePlayer = entry.getValue();
					SpectatorState state = spectatorStates.get(spectator);

					if(state == null || !(fakePlayer instanceof CraftPlayer craftFake) || !(spectator instanceof CraftPlayer craftSpectator)) continue;

					ServerPlayer nmsFake = craftFake.getHandle();
					ServerPlayer nmsSpectator = craftSpectator.getHandle();

					Vec3 prevPos = state.prevFakePosition != null ? state.prevFakePosition : nmsFake.position();
					Vec3 delta = nmsFake.position().subtract(prevPos);
					Vec3 clientPos = state.lastKnownClientPosition != null ? state.lastKnownClientPosition : nmsFake.position();

					float fakeYaw = nmsFake.getYRot();
					float fakePitch = nmsFake.getXRot();
					boolean firstTick = state.prevFakePosition == null;
					boolean posSnap = firstTick || (state.snapCooldown == 0 && clientPos.distanceToSqr(prevPos) > 0.000361);

					nmsSpectator.setPose(nmsFake.getPose());
					List<SynchedEntityData.DataValue<?>> dirtyData = nmsSpectator.getEntityData().getNonDefaultValues();
					if(dirtyData != null && !dirtyData.isEmpty()) {
						nmsSpectator.connection.send(new ClientboundSetEntityDataPacket(nmsSpectator.getId(), dirtyData));
					}

					if(posSnap) {
						nmsSpectator.connection.send(new ClientboundPlayerPositionPacket(SNAP_TELEPORT_ID, PositionMoveRotation.of(nmsFake), Set.of()));
						nmsSpectator.absSnapTo(nmsFake.getX(), nmsFake.getY(), nmsFake.getZ(), fakeYaw, fakePitch);
						state.lastKnownClientPosition = nmsFake.position();
						state.lastSentRotation = new float[]{fakeYaw, fakePitch};
						state.snapCooldown = 1;
					} else {
						nmsSpectator.connection.send(new ClientboundPlayerRotationPacket(fakeYaw, false, fakePitch, false));
						nmsSpectator.connection.send(new ClientboundSetEntityMotionPacket(nmsSpectator.getId(), new Vec3(delta.x, delta.y, delta.z)));
					}
					state.prevFakePosition = nmsFake.position();
					if(state.snapCooldown > 0) state.snapCooldown--;

					nmsSpectator.connection.send(new ClientboundRemoveEntitiesPacket(nmsFake.getId()));
				}
				updateFakePlayerVisibility();
			}
		};

		spectatorSyncTask.runTaskTimer(mcTASLang.getInstance(), 0L, 1L);
	}

	private static void updateFakePlayerVisibility() {
		for(Map.Entry<Player, Player> entry : spectatorMap.entrySet()) {
			Player spectator = entry.getKey();
			Player spectatedFake = entry.getValue();
			SpectatorState state = spectatorStates.get(spectator);
			if(state == null) continue;

			Location spectatorLocation = spectatedFake.getLocation();
			Set<Player> shouldBeHidden = new HashSet<>();

			for(Player otherFake : FakePlayerManager.getFakePlayers().values()) {
				if(otherFake.equals(spectatedFake)) continue;
				double distance = spectatorLocation.distanceSquared(otherFake.getLocation());
				if(distance <= 3) {
					shouldBeHidden.add(otherFake);
					hideFakePlayerFromSpectator(spectator, otherFake);
				} else if(state.hiddenFakePlayers.contains(otherFake)) {
					showFakePlayerToSpectator(spectator, otherFake);
				}
			}

			state.hiddenFakePlayers.clear();
			state.hiddenFakePlayers.addAll(shouldBeHidden);
		}
	}

	public static void stopSpectatorSync() {
		if(spectatorSyncTask != null) {
			spectatorSyncTask.cancel();
			spectatorSyncTask = null;
		}
	}

	private static String fmtVec(Vec3 v) {
		return String.format("(%.3f, %.5f, %.3f)", v.x, v.y, v.z);
	}

	public static void clearSpectatorMaps() {
		stopSpectatorSync();
		for(Player spectator : new ArrayList<>(spectatorMap.keySet())) {
			removeSpectator(spectator);
		}
		spectatorMap.clear();
		reverseSpectatorMap.clear();
		spectatorStates.clear();
	}
}

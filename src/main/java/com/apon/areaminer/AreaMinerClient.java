package com.apon.areaminer;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Area AutoMiner (client-side) - mines a box column by column, bottom to top.
 *
 * Setup: stand on the FLOOR of your area, in the corner where you want to start, run
 *   /amine pos1            (corner 1 = where you stand, bottom)
 * then go to the far corner at the TOP height and run
 *   /amine pos2
 * (or give coordinates: /amine pos2 x y z). The lowest Y of the two corners is the
 * floor-standing level; the floor must be the solid layer right below it.
 * Then stand in your starting corner (on the floor) and run /amine start.
 *
 * Order: it starts at the corner nearest to you, mines one full vertical column
 * (bottom to top), then the next column beside it, along the long side of the area.
 * At the end of a row it moves to the next row and comes back (snake pattern).
 *
 * Commands: /amine start | stop | status | look | walk | clear
 */
public class AreaMinerClient implements ClientModInitializer {

	private static final int MAX_VOLUME = 40000;
	private static final float MIN_HEALTH = 6.0f;
	private static final double EYE_HEIGHT = 1.62;

	private static BlockPos pos1;
	private static BlockPos pos2;
	private static boolean running = false;
	private static boolean lookAt = true;
	private static boolean walkEnabled = true;

	private static BlockPos target = null;
	private static List<BlockPos> path = new ArrayList<>();
	private static final List<int[]> order = new ArrayList<>();
	private static int orderIdx = 0;
	private static int sweeps = 0;
	private static int plans = 0;
	private static int stuckTicks = 0;
	private static int failedWalks = 0;

	@Override
	public void onInitializeClient() {
		ClientTickEvents.END_CLIENT_TICK.register(AreaMinerClient::onTick);

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) ->
			dispatcher.register(ClientCommands.literal("amine")
				.then(ClientCommands.literal("pos1")
					.executes(c -> setPos(true, null))
					.then(coords(true)))
				.then(ClientCommands.literal("pos2")
					.executes(c -> setPos(false, null))
					.then(coords(false)))
				.then(ClientCommands.literal("start").executes(c -> start()))
				.then(ClientCommands.literal("stop").executes(c -> {
					stop("Stopped.");
					return 1;
				}))
				.then(ClientCommands.literal("status").executes(c -> status()))
				.then(ClientCommands.literal("look").executes(c -> {
					lookAt = !lookAt;
					msg("Auto-aim: " + (lookAt ? "ON" : "OFF"));
					return 1;
				}))
				.then(ClientCommands.literal("walk").executes(c -> {
					walkEnabled = !walkEnabled;
					msg("Auto-walk: " + (walkEnabled ? "ON" : "OFF"));
					return 1;
				}))
				.then(ClientCommands.literal("clear").executes(c -> {
					stop(null);
					pos1 = null;
					pos2 = null;
					msg("Area cleared.");
					return 1;
				}))
			));
	}

	private static RequiredArgumentBuilder<FabricClientCommandSource, Integer> coords(boolean first) {
		return ClientCommands.argument("x", IntegerArgumentType.integer())
			.then(ClientCommands.argument("y", IntegerArgumentType.integer())
				.then(ClientCommands.argument("z", IntegerArgumentType.integer())
					.executes(c -> setPos(first, new BlockPos(
						IntegerArgumentType.getInteger(c, "x"),
						IntegerArgumentType.getInteger(c, "y"),
						IntegerArgumentType.getInteger(c, "z"))))));
	}

	// ---------------------------------------------------------------- commands

	private static int setPos(boolean first, BlockPos p) {
		Minecraft mc = Minecraft.getInstance();
		if (p == null) {
			if (mc.player == null) return 0;
			p = mc.player.blockPosition();
		}
		if (first) pos1 = p; else pos2 = p;
		msg((first ? "Pos1" : "Pos2") + " = " + p.getX() + " " + p.getY() + " " + p.getZ()
			+ (pos1 != null && pos2 != null
				? "  (size " + sizeX() + " x " + sizeZ() + " x " + sizeY() + ", floor level Y=" + minY() + ")"
				: ""));
		return 1;
	}

	private static int start() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) return 0;
		if (pos1 == null || pos2 == null) {
			msg("Set both corners first: /amine pos1 and /amine pos2");
			return 0;
		}
		long vol = (long) sizeX() * sizeY() * sizeZ();
		if (vol > MAX_VOLUME) {
			msg("Area too big (" + vol + " blocks, max " + MAX_VOLUME + ").");
			return 0;
		}
		BlockPos feet = mc.player.blockPosition();
		if (feet.getY() != minY()) {
			msg("Stand on the floor of the area first: your feet must be at Y=" + minY()
				+ " (you are at Y=" + feet.getY() + ").");
			return 0;
		}
		if (feet.getX() < minX() || feet.getX() > maxX() || feet.getZ() < minZ() || feet.getZ() > maxZ()) {
			msg("You are outside the selected area. Stand inside it and try again.");
			return 0;
		}
		buildOrder(feet);
		running = true;
		target = null;
		path = new ArrayList<>();
		orderIdx = 0;
		sweeps = 0;
		plans = 0;
		stuckTicks = 0;
		failedWalks = 0;
		msg("Mining started (" + vol + " blocks, " + order.size() + " columns). /amine stop to stop.");
		return 1;
	}

	/** Snake order of columns, starting at the corner nearest to the player. */
	private static void buildOrder(BlockPos feet) {
		order.clear();
		boolean alongX = sizeX() >= sizeZ(); // rows run along the longer side
		int a0 = alongX ? minX() : minZ();
		int a1 = alongX ? maxX() : maxZ();
		int b0 = alongX ? minZ() : minX();
		int b1 = alongX ? maxZ() : maxX();
		int pa = alongX ? feet.getX() : feet.getZ();
		int pb = alongX ? feet.getZ() : feet.getX();
		boolean aForward = Math.abs(pa - a0) <= Math.abs(pa - a1);
		boolean bForward = Math.abs(pb - b0) <= Math.abs(pb - b1);
		int rows = b1 - b0 + 1;
		int len = a1 - a0 + 1;
		for (int r = 0; r < rows; r++) {
			int b = bForward ? b0 + r : b1 - r;
			boolean fwd = (r % 2 == 0) == aForward;
			for (int i = 0; i < len; i++) {
				int a = fwd ? a0 + i : a1 - i;
				order.add(alongX ? new int[]{a, b} : new int[]{b, a});
			}
		}
	}

	private static int status() {
		if (pos1 == null || pos2 == null) {
			msg("No area selected. State: " + (running ? "RUNNING" : "idle"));
		} else {
			msg("Area " + sizeX() + " x " + sizeZ() + " x " + sizeY() + " from Y=" + minY()
				+ "  State: " + (running ? "RUNNING" : "idle")
				+ (running ? "  Column " + Math.min(orderIdx + 1, order.size()) + "/" + order.size() : "")
				+ "  Auto-aim: " + (lookAt ? "ON" : "OFF")
				+ "  Auto-walk: " + (walkEnabled ? "ON" : "OFF"));
		}
		return 1;
	}

	private static void stop(String message) {
		boolean was = running;
		running = false;
		target = null;
		path = new ArrayList<>();
		Minecraft mc = Minecraft.getInstance();
		mc.options.keyUp.setDown(false);
		if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		if (message != null) msg(was ? message : "Not running.");
	}

	// -------------------------------------------------------------------- tick

	private static void onTick(Minecraft mc) {
		if (!running) return;
		if (mc.screen != null) {
			mc.options.keyUp.setDown(false);
			return; // paused while a menu/inventory is open
		}
		boolean walking = false;
		LocalPlayer p = mc.player;
		ClientLevel lv = mc.level;
		if (p == null || lv == null || mc.gameMode == null) {
			running = false;
			return;
		}
		walking = step(mc, p, lv);
		mc.options.keyUp.setDown(running && walking);
	}

	/** One tick of work. Returns true if the forward key should be held. */
	private static boolean step(Minecraft mc, LocalPlayer p, ClientLevel lv) {
		if (p.getHealth() <= MIN_HEALTH) {
			stop("Stopped: your health is low!");
			return false;
		}
		if (p.blockPosition().getY() != minY()) {
			stop("Stopped: you left the floor level (Y=" + minY() + ").");
			return false;
		}

		// ---- walking along a planned path
		if (!path.isEmpty()) {
			BlockPos next = path.get(0);
			double dx = next.getX() + 0.5 - p.getX();
			double dz = next.getZ() + 0.5 - p.getZ();
			if (dx * dx + dz * dz < 0.09) {
				path.remove(0);
				stuckTicks = 0;
				if (path.isEmpty()) return false;
				next = path.get(0);
				dx = next.getX() + 0.5 - p.getX();
				dz = next.getZ() + 0.5 - p.getZ();
			}
			if (!walkable(lv, next.getX(), next.getZ()) || ++stuckTicks > 80) {
				path.clear();
				stuckTicks = 0;
				if (++failedWalks > 5) stop("Stopped: I keep getting stuck while walking.");
				return false;
			}
			p.setYRot((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
			return true;
		}

		// ---- mining, column by column
		if (target != null && (!inRegion(target) || !isMinable(lv, target))) {
			target = null;
		}

		if (target == null) {
			plans = 0;
			BlockPos next = nextTarget(lv);
			if (next == null) {
				if (anyRemaining(lv) && sweeps < 3) {
					sweeps++; // something fell back (sand/gravel): sweep again
					orderIdx = 0;
					return false;
				}
				if (anyRemaining(lv)) {
					stop("Finished, but a few blocks are left. Run /amine start again.");
				} else {
					stop("Done! The area is clear.");
				}
				return false;
			}
			target = next;
		}

		if (!inReach(p, target)) {
			if (!walkEnabled) {
				p.sendOverlayMessage(Component.literal("Next block is out of reach - move closer"));
				return false;
			}
			if (++plans > 4) {
				stop("Stopped: can't get in reach of the next block.");
				return false;
			}
			List<BlockPos> route = findPathTo(p, lv, target);
			if (route == null) {
				stop("Can't reach the next block (" + target.getX() + " " + target.getY() + " " + target.getZ()
					+ "). Clear a path by hand and /amine start again.");
				return false;
			}
			path = route;
			stuckTicks = 0;
			return false;
		}

		failedWalks = 0;
		selectTool(p, lv.getBlockState(target));
		if (lookAt) face(p, target);

		double ex = p.getX() - (target.getX() + 0.5);
		double ey = p.getEyeY() - (target.getY() + 0.5);
		double ez = p.getZ() - (target.getZ() + 0.5);
		Direction dir = Direction.getApproximateNearest(ex, ey, ez);
		mc.gameMode.continueDestroyBlock(target, dir);
		p.swing(InteractionHand.MAIN_HAND);
		return false;
	}

	// ----------------------------------------------------------------- targeting

	/** First column (in snake order) that still has a block; lowest block in it first. */
	private static BlockPos nextTarget(ClientLevel lv) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		while (orderIdx < order.size()) {
			int[] c = order.get(orderIdx);
			for (int y = minY(); y <= maxY(); y++) {
				m.set(c[0], y, c[1]);
				if (isMinable(lv, m) && !touchesLava(lv, m)) return m.immutable();
			}
			orderIdx++;
		}
		return null;
	}

	private static boolean anyRemaining(ClientLevel lv) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int y = minY(); y <= maxY(); y++) {
			for (int x = minX(); x <= maxX(); x++) {
				for (int z = minZ(); z <= maxZ(); z++) {
					m.set(x, y, z);
					if (isMinable(lv, m) && !touchesLava(lv, m)) return true;
				}
			}
		}
		return false;
	}

	// ------------------------------------------------------------------- walking

	/** BFS over walkable floor cells to the nearest cell from which the goal block is in reach. */
	private static List<BlockPos> findPathTo(LocalPlayer p, ClientLevel lv, BlockPos goal) {
		int w = sizeX(), d = sizeZ();
		int sx = p.blockPosition().getX(), sz = p.blockPosition().getZ();
		if (sx < minX() || sx > maxX() || sz < minZ() || sz > maxZ()) return null;

		int[] prev = new int[w * d];
		Arrays.fill(prev, -2);
		int start = (sx - minX()) * d + (sz - minZ());
		prev[start] = -1;
		ArrayDeque<Integer> queue = new ArrayDeque<>();
		queue.add(start);
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		double r = reachR(p);

		while (!queue.isEmpty()) {
			int cur = queue.poll();
			int cx = minX() + cur / d, cz = minZ() + cur % d;
			if (within(cx + 0.5, minY() + EYE_HEIGHT, cz + 0.5, goal.getX(), goal.getY(), goal.getZ(), r)) {
				List<BlockPos> out = new ArrayList<>();
				int idx = cur;
				out.add(new BlockPos(cx, minY(), cz));
				while (prev[idx] >= 0) {
					idx = prev[idx];
					out.add(new BlockPos(minX() + idx / d, minY(), minZ() + idx % d));
				}
				Collections.reverse(out);
				if (out.size() > 1) out.remove(0); // drop the cell we are already in
				return out;
			}
			for (int[] dir : dirs) {
				int nx = cx + dir[0], nz = cz + dir[1];
				if (nx < minX() || nx > maxX() || nz < minZ() || nz > maxZ()) continue;
				int ni = (nx - minX()) * d + (nz - minZ());
				if (prev[ni] != -2) continue;
				if (!walkable(lv, nx, nz)) continue;
				prev[ni] = cur;
				queue.add(ni);
			}
		}
		return null;
	}

	/** Feet + head cells are free to walk through and there is a solid floor below. */
	private static boolean walkable(ClientLevel lv, int x, int z) {
		int y = minY();
		BlockPos feet = new BlockPos(x, y, z);
		BlockPos head = new BlockPos(x, y + 1, z);
		BlockPos floor = new BlockPos(x, y - 1, z);
		return passable(lv, feet) && passable(lv, head) && solidFloor(lv, floor);
	}

	private static boolean passable(ClientLevel lv, BlockPos pos) {
		BlockState st = lv.getBlockState(pos);
		if (st.getBlock() instanceof LiquidBlock) return false;
		if (!lv.getFluidState(pos).isEmpty()) return false;
		return st.getCollisionShape(lv, pos).isEmpty();
	}

	private static boolean solidFloor(ClientLevel lv, BlockPos pos) {
		BlockState st = lv.getBlockState(pos);
		if (st.getBlock() instanceof LiquidBlock) return false;
		return !st.getCollisionShape(lv, pos).isEmpty();
	}

	// ------------------------------------------------------------------- blocks

	private static boolean isMinable(ClientLevel lv, BlockPos pos) {
		BlockState st = lv.getBlockState(pos);
		if (st.isAir() || st.getBlock() instanceof LiquidBlock) return false;
		return st.getDestroySpeed(lv, pos) >= 0.0f; // bedrock etc. are -1
	}

	private static boolean touchesLava(ClientLevel lv, BlockPos pos) {
		for (Direction d : Direction.values()) {
			if (lv.getFluidState(pos.relative(d)).is(FluidTags.LAVA)) return true;
		}
		return false;
	}

	// ----------------------------------------------------------------- distances

	private static double reachR(LocalPlayer p) {
		return Math.min(p.blockInteractionRange(), 4.5) - 0.05;
	}

	private static boolean inReach(LocalPlayer p, BlockPos pos) {
		return within(p.getX(), p.getEyeY(), p.getZ(), pos.getX(), pos.getY(), pos.getZ(), reachR(p) + 0.1);
	}

	/** Distance from the eye to the closest point of the block's cube. */
	private static double distSq(double ex, double ey, double ez, int bx, int by, int bz) {
		double dx = Math.max(Math.max(bx - ex, ex - (bx + 1)), 0.0);
		double dy = Math.max(Math.max(by - ey, ey - (by + 1)), 0.0);
		double dz = Math.max(Math.max(bz - ez, ez - (bz + 1)), 0.0);
		return dx * dx + dy * dy + dz * dz;
	}

	private static boolean within(double ex, double ey, double ez, int bx, int by, int bz, double r) {
		return distSq(ex, ey, ez, bx, by, bz) <= r * r;
	}

	// ------------------------------------------------------------------- region

	private static int minX() { return Math.min(pos1.getX(), pos2.getX()); }
	private static int maxX() { return Math.max(pos1.getX(), pos2.getX()); }
	private static int minY() { return Math.min(pos1.getY(), pos2.getY()); }
	private static int maxY() { return Math.max(pos1.getY(), pos2.getY()); }
	private static int minZ() { return Math.min(pos1.getZ(), pos2.getZ()); }
	private static int maxZ() { return Math.max(pos1.getZ(), pos2.getZ()); }
	private static int sizeX() { return maxX() - minX() + 1; }
	private static int sizeY() { return maxY() - minY() + 1; }
	private static int sizeZ() { return maxZ() - minZ() + 1; }

	private static boolean inRegion(BlockPos p) {
		return p.getX() >= minX() && p.getX() <= maxX()
			&& p.getY() >= minY() && p.getY() <= maxY()
			&& p.getZ() >= minZ() && p.getZ() <= maxZ();
	}

	// ------------------------------------------------------------------ helpers

	private static void selectTool(LocalPlayer p, BlockState st) {
		Inventory inv = p.getInventory();
		int cur = inv.getSelectedSlot();
		float best = inv.getItem(cur).getDestroySpeed(st);
		int bestSlot = cur;
		for (int i = 0; i < 9; i++) {
			float sp = inv.getItem(i).getDestroySpeed(st);
			if (sp > best) {
				best = sp;
				bestSlot = i;
			}
		}
		if (bestSlot != cur) inv.setSelectedSlot(bestSlot);
	}

	private static void face(LocalPlayer p, BlockPos pos) {
		double dx = pos.getX() + 0.5 - p.getX();
		double dy = pos.getY() + 0.5 - p.getEyeY();
		double dz = pos.getZ() + 0.5 - p.getZ();
		double h = Math.sqrt(dx * dx + dz * dz);
		p.setYRot((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
		p.setXRot((float) -Math.toDegrees(Math.atan2(dy, h)));
	}

	private static void msg(String text) {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null) p.sendSystemMessage(Component.literal("[AutoMiner] " + text));
	}
			}

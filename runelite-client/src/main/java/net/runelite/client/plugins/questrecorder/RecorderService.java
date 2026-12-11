/*
 * Copyright (c) 2026, vivaelnino9
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions and/or derivative works of this software must retain the above copyright notice, this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package net.runelite.client.plugins.questrecorder;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Actor;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameObject;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.ObjectComposition;
import net.runelite.api.Player;
import net.runelite.api.TileItem;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.InteractingChanged;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.events.WidgetClosed;
import net.runelite.api.widgets.Widget;
import net.runelite.client.util.Filepath;
import net.runelite.client.util.Text;

/**
 * Records a session of in-game events to a JSON Lines (.jsonl) trace file.
 *
 * <p>Threading model: all {@code record*} / {@code on*} methods must be called
 * on the client thread (they read live client state). Events are snapshotted
 * into plain strings and handed to a single background writer thread, so no
 * disk IO ever happens on the client thread. {@link #start} / {@link #stop}
 * are likewise expected on the client thread (the panel routes through
 * ClientThread).</p>
 *
 * <p>Each line is a self-contained JSON object with, at minimum:
 * {@code seq} (monotonic per session), {@code t} (ISO-8601 wall clock),
 * {@code tick} (client tick count, 1 tick = 0/6s of game time),
 * {@code type}, and - when known - {@code pos} ({@code x,y,plane,region}).</p>
 */
@Slf4j
public class RecorderService
{
	// OSRS container ids (the legacy InventoryID enum is deprecated and
	// gameval.InventoryID has no equivalents for these three; verified
	// against the enum values in runelite-api 1.13.10).
	private static final int CONTAINER_INVENTORY = 93;
	private static final int CONTAINER_EQUIPMENT = 94;
	private static final int CONTAINER_BANK = 95;

	/** Supplies the plugin data directory; invoked lazily on the writer thread. */
	public interface DirectorySupplier
	{
		Filepath get() throws IOException;
	}

	private static final int MAX_WIDGET_ENTRIES = 250;
	private static final int MAX_WIDGET_DEPTH = 6;
	private static final int FLUSH_EVERY_LINES = 25;
	private static final int SNAPSHOT_EVERY_TICKS = 25;
	private static final int MAX_TEXT_LENGTH = 500;

	/**
	 * Chat types worth keeping for objective-writing. Deliberately excludes
	 * every player-to-player channel (public, private, friends, clan, trade).
	 */
	private static final Set<ChatMessageType> RECORDED_CHAT_TYPES = new HashSet<>();

	static
	{
		RECORDED_CHAT_TYPES.add(ChatMessageType.GAMEMESSAGE);
		RECORDED_CHAT_TYPES.add(ChatMessageType.ENGINE);
		RECORDED_CHAT_TYPES.add(ChatMessageType.DIALOG);
		RECORDED_CHAT_TYPES.add(ChatMessageType.MESBOX);
		RECORDED_CHAT_TYPES.add(ChatMessageType.NPC_SAY);
		RECORDED_CHAT_TYPES.add(ChatMessageType.SPAM);
		RECORDED_CHAT_TYPES.add(ChatMessageType.LEVELUPMESSAGE);
		RECORDED_CHAT_TYPES.add(ChatMessageType.WELCOME);
		RECORDED_CHAT_TYPES.add(ChatMessageType.ITEM_EXAMINE);
		RECORDED_CHAT_TYPES.add(ChatMessageType.NPC_EXAMINE);
		RECORDED_CHAT_TYPES.add(ChatMessageType.OBJECT_EXAMINE);
	}

	@Inject
	private Client client;

	@Inject
	private Gson gson;

	private ExecutorService executor;
	private BufferedWriter writer; // writer thread only
	private int linesSinceFlush; // writer thread only

	private volatile boolean recording;
	private volatile long eventCount;
	private volatile String currentFileName;
	private volatile String positionDisplay = "-";
	private DirectorySupplier directorySupplier;

	private String objective;
	private boolean recordVarps = true;
	private boolean recordWidgetContents = true;
	private boolean recordSpawns = true;
	private boolean recordChat = true;
	private final Set<Integer> ignoredVarIds = new HashSet<>();

	// Client-thread confined state.
	private long seq;
	private WorldPoint lastPos;
	private int lastSnapshotTick = -10000;
	private boolean playerIdentified;
	private final Map<String, Long> lastVarValues = new HashMap<>();
	private final Map<Integer, int[][]> lastContainers = new HashMap<>();

	public void setDirectorySupplier(DirectorySupplier directorySupplier)
	{
		this.directorySupplier = directorySupplier;
	}

	public void applyConfig(QuestRecorderConfig config)
	{
		recordVarps = config.recordVarps();
		recordWidgetContents = config.recordWidgetContents();
		recordSpawns = config.recordSpawns();
		recordChat = config.recordChat();
		ignoredVarIds.clear();
		String raw = config.ignoredVarIds();
		if (raw != null)
		{
			for (String part : raw.split(","))
			{
				try
				{
					int id = Integer.parseInt(part.trim());
					if (id >= 0)
					{
						ignoredVarIds.add(id);
					}
				}
				catch (NumberFormatException ignored)
				{
				}
			}
		}
	}

	public boolean isRecording()
	{
		return recording;
	}

	public long getEventCount()
	{
		return eventCount;
	}

	public String getCurrentFileName()
	{
		return currentFileName;
	}

	public String getPositionDisplay()
	{
		return positionDisplay;
	}

	private synchronized ExecutorService ensureExecutor()
	{
		if (executor == null || executor.isShutdown())
		{
			executor = Executors.newSingleThreadExecutor(r ->
			{
				Thread t = new Thread(r, "quest-recorder-writer");
				t.setDaemon(true);
				return t;
			});
		}
		return executor;
	}

	/** Starts a new session. Client thread only. */
	public synchronized void start(String objectiveName)
	{
		if (recording)
		{
			return;
		}
		this.objective = (objectiveName == null || objectiveName.trim().isEmpty())
			? "recording" : objectiveName.trim();
		seq = 0;
		eventCount = 0;
		lastPos = null;
		lastSnapshotTick = -10000;
		playerIdentified = false;
		lastVarValues.clear();
		lastContainers.clear();

		String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
		currentFileName = sanitizeFileName(objective) + "_" + stamp + ".jsonl";

		recording = true;
		ensureExecutor().submit(this::openWriter);

		JsonObject e = base("session_start");
		e.addProperty("objective", objective);
		e.addProperty("world", client.getWorld());
		e.addProperty("revision", client.getRevision());
		e.addProperty("buildId", nullSafe(client.getBuildID()));
		Player lp = client.getLocalPlayer();
		e.addProperty("player", lp == null ? "" : nullSafe(lp.getName()));
		e.addProperty("gameState", String.valueOf(client.getGameState()));
		enqueue(e);

		// Starting inventory/equipment is essential context for a fresh account.
		recordContainerSnapshot(CONTAINER_INVENTORY);
		recordContainerSnapshot(CONTAINER_EQUIPMENT);
	}

	/** Stops the current session. Client thread only (or plugin shutdown). */
	public synchronized void stop(String reason)
	{
		if (!recording)
		{
			return;
		}
		JsonObject e = base("session_stop");
		e.addProperty("reason", reason);
		e.addProperty("events", eventCount);
		enqueue(e);
		recording = false;
		ensureExecutor().submit(this::closeWriter);
	}

	/**
	 * Queues Markdown-draft generation for the just-stopped session, behind
	 * the writer-close task on the same single-thread executor (so the trace
	 * file is fully flushed first). The callback receives the draft file
	 * path, or null on failure; it runs on the writer thread.
	 */
	public void summarizeAsync(Consumer<String> onDone)
	{
		final String fileName = currentFileName;
		if (fileName == null || directorySupplier == null)
		{
			onDone.accept(null);
			return;
		}
		ensureExecutor().submit(() ->
		{
			try
			{
				Filepath dir = directorySupplier.get().joinSegment("sessions");
				Filepath file = dir.join(fileName);
				String mdPath = TraceSummarizer.summarizeFile(file, gson);
				onDone.accept(mdPath);
			}
			catch (Exception ex)
			{
				log.error("Quest Recorder: failed to generate summary draft", ex);
				onDone.accept(null);
			}
		});
	}

	/** Plugin shutdown: stop recording if needed and stop the writer thread. */
	public synchronized void shutdown()
	{
		stop("plugin_shutdown");
		if (executor != null)
		{
			// Non-blocking; already-queued writes (including close) still run.
			executor.shutdown();
		}
	}

	public void recordMarker(String label)
	{
		if (!recording)
		{
			return;
		}
		JsonObject e = base("marker");
		e.addProperty("label", (label == null || label.trim().isEmpty()) ? "marker" : label.trim());
		Player lp = client.getLocalPlayer();
		if (lp != null)
		{
			e.addProperty("animation", lp.getAnimation());
			Actor target = lp.getInteracting();
			if (target != null)
			{
				e.add("interacting", describeActor(target));
			}
		}
		enqueue(e);
	}

	public void recordLoggedIn()
	{
		if (!recording)
		{
			return;
		}
		JsonObject e = base("logged_in");
		e.addProperty("world", client.getWorld());
		Player lp = client.getLocalPlayer();
		e.addProperty("player", lp == null ? "" : nullSafe(lp.getName()));
		enqueue(e);
		recordContainerSnapshot(CONTAINER_INVENTORY);
		recordContainerSnapshot(CONTAINER_EQUIPMENT);
	}

	public void onGameTick()
	{
		if (!recording)
		{
			return;
		}
		// The local player name isn't populated at session_start/login
		// time; emit it once, the first tick it becomes available.
		if (!playerIdentified)
		{
			Player lp = client.getLocalPlayer();
			String name = lp == null ? null : lp.getName();
			if (name != null && !name.isEmpty())
			{
				playerIdentified = true;
				JsonObject e = base("player_identified");
				e.addProperty("player", name);
				enqueue(e);
			}
		}
		WorldPoint p = playerPos();
		if (p == null)
		{
			return;
		}
		positionDisplay = "(" + p.getX() + ", " + p.getY() + ", " + p.getPlane() + ")";
		if (lastPos != null && !p.equals(lastPos))
		{
			JsonObject e = base("player_move");
			addPoint(e, "from", lastPos);
			addPoint(e, "to", p);
			enqueue(e);
		}
		lastPos = p;

		int tick = client.getTickCount();
		if (tick - lastSnapshotTick >= SNAPSHOT_EVERY_TICKS)
		{
			lastSnapshotTick = tick;
			JsonObject e = base("tick_snapshot");
			Player lp = client.getLocalPlayer();
			if (lp != null)
			{
				e.addProperty("animation", lp.getAnimation());
				Actor target = lp.getInteracting();
				if (target != null)
				{
					e.add("interacting", describeActor(target));
				}
			}
			enqueue(e);
		}
	}

	public void recordVarbitChanged(VarbitChanged ev)
	{
		if (!recording || !recordVarps)
		{
			return;
		}
		boolean isVarbit = ev.getVarbitId() != -1;
		int id = isVarbit ? ev.getVarbitId() : ev.getVarpId();
		if (ignoredVarIds.contains(id) || ignoredVarIds.contains(ev.getVarpId()) || ignoredVarIds.contains(ev.getVarbitId()))
		{
			return;
		}
		String kind = isVarbit ? "varbit" : "varp";
		String key = kind + ":" + id;
		Long prev = lastVarValues.get(key);

		JsonObject e = base(kind + "_changed");
		e.addProperty("varpId", ev.getVarpId());
		e.addProperty("varbitId", ev.getVarbitId());
		e.addProperty("value", ev.getLongValue());
		if (prev != null)
		{
			e.addProperty("prevValue", prev.longValue());
		}
		lastVarValues.put(key, ev.getLongValue());
		enqueue(e);
	}

	public void recordMenuClicked(MenuOptionClicked ev)
	{
		if (!recording)
		{
			return;
		}
		JsonObject e = base("menu_entry_clicked");
		e.addProperty("option", nullSafe(strip(ev.getMenuOption())));
		e.addProperty("target", nullSafe(strip(ev.getMenuTarget())));
		e.addProperty("action", ev.getMenuAction() == null ? "" : ev.getMenuAction().name());
		e.addProperty("identifier", ev.getMenuEntry() == null ? -1 : ev.getMenuEntry().getIdentifier());
		e.addProperty("param0", ev.getParam0());
		e.addProperty("param1", ev.getParam1());
		e.addProperty("itemId", ev.getItemId());
		e.addProperty("itemOp", ev.getItemOp());
		if (ev.getItemId() > 0)
		{
			String name = itemName(ev.getItemId());
			if (name != null)
			{
				e.addProperty("itemName", name);
			}
		}

		Widget w = ev.getWidget();
		if (w != null)
		{
			int widgetId = w.getId();
			if (widgetId >= 0)
			{
				e.addProperty("widgetId", widgetId);
				e.addProperty("widgetGroup", widgetId >> 16);
				e.addProperty("widgetChild", widgetId & 0xFFFF);
			}
			String text = strip(w.getText());
			if (!text.isEmpty())
			{
				e.addProperty("widgetText", truncate(text, MAX_TEXT_LENGTH));
			}
			if (w.getItemId() > 0)
			{
				e.addProperty("widgetItemId", w.getItemId());
			}
		}

		if (ev.getMenuEntry() != null)
		{
			NPC npc = ev.getMenuEntry().getNpc();
			if (npc != null)
			{
				e.addProperty("npcId", npc.getId());
				e.addProperty("npcName", nullSafe(npc.getName()));
				if (npc.getWorldLocation() != null)
				{
					addPoint(e, "npcPos", npc.getWorldLocation());
				}
			}
			Player player = ev.getMenuEntry().getPlayer();
			if (player != null)
			{
				e.addProperty("clickedPlayer", nullSafe(player.getName()));
				if (player.getWorldLocation() != null)
				{
					addPoint(e, "clickedPlayerPos", player.getWorldLocation());
				}
			}
		}
		enqueue(e);
	}

	public void recordWidgetLoaded(int groupId)
	{
		if (!recording)
		{
			return;
		}
		JsonObject e = base("widget_loaded");
		e.addProperty("groupId", groupId);
		if (recordWidgetContents)
		{
			Widget root = findWidgetRoot(groupId);
			if (root != null)
			{
				JsonArray entries = new JsonArray();
				walkWidget(root, 0, entries);
				e.add("widgets", entries);
			}
		}
		enqueue(e);
	}

	public void recordWidgetClosed(WidgetClosed ev)
	{
		if (!recording)
		{
			return;
		}
		JsonObject e = base("widget_closed");
		e.addProperty("groupId", ev.getGroupId());
		e.addProperty("modalMode", ev.getModalMode());
		e.addProperty("unload", ev.isUnload());
		enqueue(e);
	}

	public void recordNpc(NPC npc, boolean spawned)
	{
		if (!recording || !recordSpawns || npc == null)
		{
			return;
		}
		JsonObject e = base(spawned ? "npc_spawned" : "npc_despawned");
		e.addProperty("npcId", npc.getId());
		e.addProperty("name", nullSafe(npc.getName()));
		e.addProperty("combatLevel", npc.getCombatLevel());
		e.addProperty("index", npc.getIndex());
		if (npc.getWorldLocation() != null)
		{
			addPoint(e, "npcPos", npc.getWorldLocation());
		}
		enqueue(e);
	}

	public void recordGameObject(GameObject obj, boolean spawned)
	{
		if (!recording || !recordSpawns || obj == null)
		{
			return;
		}
		JsonObject e = base(spawned ? "object_spawned" : "object_despawned");
		e.addProperty("objectId", obj.getId());
		String name = objectName(obj.getId());
		if (name != null)
		{
			e.addProperty("name", name);
		}
		if (obj.getWorldLocation() != null)
		{
			addPoint(e, "objectPos", obj.getWorldLocation());
		}
		enqueue(e);
	}

	public void recordContainerChanged(ItemContainerChanged ev)
	{
		if (!recording)
		{
			return;
		}
		ItemContainer container = ev.getItemContainer();
		if (container == null)
		{
			return;
		}
		int containerId = ev.getContainerId();
		int[][] cur = snapshotOf(container);
		int[][] prev = lastContainers.get(containerId);
		JsonArray deltas = new JsonArray();
		int n = Math.max(cur.length, prev == null ? 0 : prev.length);
		for (int slot = 0; slot < n; slot++)
		{
			int prevId = prev != null && slot < prev.length ? prev[slot][0] : 0;
			int prevQty = prev != null && slot < prev.length ? prev[slot][1] : 0;
			int curId = slot < cur.length ? cur[slot][0] : 0;
			int curQty = slot < cur.length ? cur[slot][1] : 0;
			if (prevId == curId && prevQty == curQty)
			{
				continue;
			}
			JsonObject d = new JsonObject();
			d.addProperty("slot", slot);
			d.addProperty("prevItemId", prevId);
			d.addProperty("prevQty", prevQty);
			d.addProperty("itemId", curId);
			d.addProperty("qty", curQty);
			if (curId > 0)
			{
				String name = itemName(curId);
				if (name != null)
				{
					d.addProperty("itemName", name);
				}
			}
			if (prevId > 0 && prevId != curId)
			{
				String name = itemName(prevId);
				if (name != null)
				{
					d.addProperty("prevItemName", name);
				}
			}
			deltas.add(d);
		}
		lastContainers.put(containerId, cur);
		if (deltas.size() == 0)
		{
			return;
		}
		JsonObject e = base("inventory_delta");
		e.addProperty("containerId", containerId);
		String cname = containerName(containerId);
		if (cname != null)
		{
			e.addProperty("container", cname);
		}
		e.add("deltas", deltas);
		enqueue(e);
	}

	public void recordGroundItem(TileItem item, WorldPoint loc, boolean spawned)
	{
		if (!recording || item == null)
		{
			return;
		}
		JsonObject e = base(spawned ? "ground_item_spawned" : "ground_item_despawned");
		e.addProperty("itemId", item.getId());
		String name = itemName(item.getId());
		if (name != null)
		{
			e.addProperty("itemName", name);
		}
		e.addProperty("qty", item.getQuantity());
		if (loc != null)
		{
			addPoint(e, "itemPos", loc);
		}
		enqueue(e);
	}

	public void recordChat(ChatMessage ev)
	{
		if (!recording || !recordChat)
		{
			return;
		}
		if (!RECORDED_CHAT_TYPES.contains(ev.getType()))
		{
			return;
		}
		JsonObject e = base("chat");
		e.addProperty("chatType", ev.getType() == null ? "" : ev.getType().name());
		e.addProperty("name", nullSafe(strip(ev.getName())));
		e.addProperty("message", truncate(nullSafe(strip(ev.getMessage())), MAX_TEXT_LENGTH));
		enqueue(e);
	}

	public void recordAnimationChanged(AnimationChanged ev)
	{
		if (!recording || ev.getActor() == null)
		{
			return;
		}
		if (ev.getActor() != client.getLocalPlayer())
		{
			return;
		}
		JsonObject e = base("animation_changed");
		e.addProperty("animation", ev.getActor().getAnimation());
		enqueue(e);
	}

	public void recordInteractingChanged(InteractingChanged ev)
	{
		if (!recording || ev.getSource() == null)
		{
			return;
		}
		if (ev.getSource() != client.getLocalPlayer())
		{
			return;
		}
		JsonObject e = base("interacting_changed");
		if (ev.getTarget() == null)
		{
			e.addProperty("target", "none");
		}
		else
		{
			e.add("target", describeActor(ev.getTarget()));
		}
		enqueue(e);
	}

	public void recordStatChanged(StatChanged ev)
	{
		if (!recording || ev.getSkill() == null)
		{
			return;
		}
		JsonObject e = base("stat_changed");
		e.addProperty("skill", ev.getSkill().name());
		e.addProperty("level", ev.getLevel());
		e.addProperty("boostedLevel", ev.getBoostedLevel());
		e.addProperty("xp", ev.getXp());
		enqueue(e);
	}

	// -- internals ---------------------------------------------------------

	private void recordContainerSnapshot(int containerId)
	{
		ItemContainer container = client.getItemContainer(containerId);
		if (container == null)
		{
			return;
		}
		int[][] cur = snapshotOf(container);
		lastContainers.put(containerId, cur);
		JsonArray items = new JsonArray();
		for (int slot = 0; slot < cur.length; slot++)
		{
			if (cur[slot][0] <= 0)
			{
				continue;
			}
			JsonObject d = new JsonObject();
			d.addProperty("slot", slot);
			d.addProperty("itemId", cur[slot][0]);
			d.addProperty("qty", cur[slot][1]);
			String name = itemName(cur[slot][0]);
			if (name != null)
			{
				d.addProperty("itemName", name);
			}
			items.add(d);
		}
		JsonObject e = base("container_snapshot");
		e.addProperty("containerId", containerId);
		String cname = containerName(containerId);
		if (cname != null)
		{
			e.addProperty("container", cname);
		}
		e.add("items", items);
		enqueue(e);
	}

	private static int[][] snapshotOf(ItemContainer container)
	{
		Item[] items = container.getItems();
		if (items == null)
		{
			return new int[0][];
		}
		int[][] out = new int[items.length][2];
		for (int i = 0; i < items.length; i++)
		{
			if (items[i] != null)
			{
				out[i][0] = items[i].getId();
				out[i][1] = items[i].getQuantity();
			}
		}
		return out;
	}

	private Widget findWidgetRoot(int groupId)
	{
		Widget[] roots = client.getWidgetRoots();
		if (roots == null)
		{
			return null;
		}
		for (Widget root : roots)
		{
			if (root != null && (root.getId() >> 16) == groupId)
			{
				return root;
			}
		}
		return null;
	}

	private void walkWidget(Widget w, int depth, JsonArray out)
	{
		if (w == null || depth > MAX_WIDGET_DEPTH || out.size() >= MAX_WIDGET_ENTRIES)
		{
			return;
		}
		if (!w.isHidden())
		{
			String text = strip(w.getText());
			String name = strip(w.getName());
			if (!text.isEmpty() || w.getItemId() > 0)
			{
				JsonObject node = new JsonObject();
				node.addProperty("id", w.getId());
				node.addProperty("index", w.getIndex());
				if (!text.isEmpty())
				{
					node.addProperty("text", truncate(text, 160));
				}
				if (!name.isEmpty())
				{
					node.addProperty("name", truncate(name, 80));
				}
				if (w.getItemId() > 0)
				{
					node.addProperty("itemId", w.getItemId());
					node.addProperty("itemQty", w.getItemQuantity());
					String iname = itemName(w.getItemId());
					if (iname != null)
					{
						node.addProperty("itemName", iname);
					}
				}
				out.add(node);
			}
		}
		Widget[] kids = w.getDynamicChildren();
		if (kids == null || kids.length == 0)
		{
			kids = w.getChildren();
		}
		if (kids != null)
		{
			for (Widget kid : kids)
			{
				if (out.size() >= MAX_WIDGET_ENTRIES)
				{
					return;
				}
				walkWidget(kid, depth + 1, out);
			}
		}
	}

	private JsonObject describeActor(Actor actor)
	{
		JsonObject o = new JsonObject();
		o.addProperty("name", nullSafe(actor.getName()));
		if (actor instanceof NPC)
		{
			o.addProperty("kind", "NPC");
			o.addProperty("npcId", ((NPC) actor).getId());
		}
		else if (actor instanceof Player)
		{
			o.addProperty("kind", "PLAYER");
		}
		else
		{
			o.addProperty("kind", "ACTOR");
		}
		if (actor.getWorldLocation() != null)
		{
			addPoint(o, "pos", actor.getWorldLocation());
		}
		return o;
	}

	private JsonObject base(String type)
	{
		JsonObject o = new JsonObject();
		o.addProperty("seq", ++seq);
		o.addProperty("t", Instant.now().toString());
		o.addProperty("tick", client.getTickCount());
		o.addProperty("type", type);
		WorldPoint p = playerPos();
		if (p != null)
		{
			addPoint(o, "pos", p);
		}
		boolean instanced = false;
		try
		{
			Player lp = client.getLocalPlayer();
			instanced = lp != null && lp.getWorldView() != null && lp.getWorldView().isInstance();
		}
		catch (Exception ignored)
		{
		}
		o.addProperty("instanced", instanced);
		return o;
	}

	private void enqueue(JsonObject e)
	{
		String line = gson.toJson(e);
		eventCount++;
		ensureExecutor().submit(() -> writeLine(line));
	}

	private WorldPoint playerPos()
	{
		try
		{
			Player lp = client.getLocalPlayer();
			return lp == null ? null : lp.getWorldLocation();
		}
		catch (Exception ignored)
		{
			return null;
		}
	}

	private static void addPoint(JsonObject o, String name, WorldPoint p)
	{
		if (p == null)
		{
			return;
		}
		JsonObject a = new JsonObject();
		a.addProperty("x", p.getX());
		a.addProperty("y", p.getY());
		a.addProperty("plane", p.getPlane());
		a.addProperty("region", p.getRegionID());
		o.add(name, a);
	}

	private String itemName(int itemId)
	{
		try
		{
			ItemComposition c = client.getItemDefinition(itemId);
			return c == null ? null : c.getName();
		}
		catch (Exception ignored)
		{
			return null;
		}
	}

	private String objectName(int objectId)
	{
		try
		{
			ObjectComposition c = client.getObjectDefinition(objectId);
			return c == null ? null : c.getName();
		}
		catch (Exception ignored)
		{
			return null;
		}
	}

	private static String containerName(int containerId)
	{
		if (containerId == CONTAINER_INVENTORY)
		{
			return "INVENTORY";
		}
		if (containerId == CONTAINER_EQUIPMENT)
		{
			return "EQUIPMENT";
		}
		if (containerId == CONTAINER_BANK)
		{
			return "BANK";
		}
		return null;
	}

	private void openWriter()
	{
		try
		{
			if (directorySupplier == null)
			{
				log.error("Quest Recorder: no data directory configured");
				return;
			}
			Filepath dir = directorySupplier.get().joinSegment("sessions");
			dir.createDirectories();
			Filepath file = dir.join(currentFileName);
			writer = file.openBufferedWriter(StandardOpenOption.CREATE, StandardOpenOption.WRITE);
		}
		catch (IOException ex)
		{
			log.error("Quest Recorder: failed to open trace file", ex);
		}
	}

	private void writeLine(String line)
	{
		if (writer == null)
		{
			return;
		}
		try
		{
			writer.write(line);
			writer.newLine();
			if (++linesSinceFlush >= FLUSH_EVERY_LINES)
			{
				linesSinceFlush = 0;
				writer.flush();
			}
		}
		catch (IOException ex)
		{
			log.error("Quest Recorder: failed to write trace line", ex);
		}
	}

	private void closeWriter()
	{
		if (writer != null)
		{
			try
			{
				writer.flush();
				writer.close();
			}
			catch (IOException ex)
			{
				log.error("Quest Recorder: failed to close trace file", ex);
			}
			writer = null;
		}
	}

	private static String strip(String s)
	{
		if (s == null)
		{
			return "";
		}
		return Text.removeTags(s).trim();
	}

	private static String nullSafe(String s)
	{
		return s == null ? "" : s;
	}

	private static String truncate(String s, int max)
	{
		return s.length() <= max ? s : s.substring(0, max);
	}

	private static String sanitizeFileName(String s)
	{
		String cleaned = s.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("_+", "_");
		cleaned = cleaned.replaceAll("^_+|_+$", "");
		return cleaned.isEmpty() ? "objective" : cleaned;
	}
}

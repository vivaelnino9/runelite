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
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.runelite.client.util.Filepath;
import net.runelite.client.util.Text;

/**
 * Condenses a recorded trace into a Markdown bot-objective draft.
 *
 * <p>This is the in-client counterpart of {@code tools/summarize_trace.py}
 * (which remains canonical for re-runs with custom thresholds). Defaults
 * here match the Python tool: varps/varbits changing more than 40 times are
 * treated as noisy, spawns more than 25 tiles away are hidden.</p>
 *
 * <p>All methods are pure file/string work and must be called off the
 * client thread (the recorder's writer thread does so).</p>
 */
public final class TraceSummarizer
{
	static final int VAR_THRESHOLD = 40;
	static final int NEAR_DIST = 25;
	private static final int TELEPORT_DISTANCE = 12;

	private TraceSummarizer()
	{
	}

	/** Reads a .jsonl trace, writes a sibling .md draft, returns its path. */
	public static String summarizeFile(Filepath traceFile, Gson gson) throws IOException
	{
		List<JsonObject> events = new ArrayList<>();
		int bad = 0;
		try (BufferedReader reader = traceFile.openBufferedReader())
		{
			String line;
			while ((line = reader.readLine()) != null)
			{
				if (line.trim().isEmpty())
				{
					continue;
				}
				try
				{
					JsonObject obj = gson.fromJson(line, JsonObject.class);
					if (obj != null)
					{
						events.add(obj);
					}
					else
					{
						bad++;
					}
				}
				catch (JsonSyntaxException ex)
				{
					bad++;
				}
			}
		}
		String md = summarize(events, bad, traceFile.getFileName());
		String name = traceFile.getFileName();
		String mdName = name.endsWith(".jsonl")
			? name.substring(0, name.length() - ".jsonl".length()) + ".md"
			: name + ".md";
		Filepath outFile = traceFile.getParent().join(mdName);
		outFile.write(md, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
		return outFile.toString();
	}

	// -- model helpers ---------------------------------------------------------

	private static class Pt
	{
		int x;
		int y;
		int plane;
		int region;

		String fmt()
		{
			return "(" + x + ", " + y + ", " + plane + ")";
		}
	}

	private static class VarRec
	{
		String kind;
		int id;
		int changes;
		long first;
		long last;
		int firstTick;
		int lastTick;
	}

	private static class NamedRec
	{
		String name = "";
		int count;
		int level = -1;
	}

	public static String summarize(List<JsonObject> events, int badLines, String sourceName)
	{
		Map<String, VarRec> vars = new LinkedHashMap<>();
		Map<Integer, NamedRec> items = new HashMap<>();
		Map<Integer, NamedRec> npcs = new HashMap<>();
		Map<Integer, NamedRec> objects = new HashMap<>();
		Map<String, long[]> skills = new HashMap<>();
		Map<String, Integer> typeCounts = new TreeMap<>();

		for (JsonObject e : events)
		{
			String type = str(e, "type");
			typeCounts.merge(type, 1, Integer::sum);
			collectStats(e, type, vars, items, npcs, objects, skills);
		}

		Map<Integer, String> itemNames = new HashMap<>();
		for (Map.Entry<Integer, NamedRec> en : items.entrySet())
		{
			itemNames.put(en.getKey(), en.getValue().name);
		}

		List<String> timeline = new ArrayList<>();
		List<String> skeleton = new ArrayList<>();
		Map<String, Integer> suppressed = new TreeMap<>();
		List<JsonObject> walkRun = new ArrayList<>();

		Map<String, Long> varPrev = new HashMap<>();
		Map<String, Integer> skillLevel = new HashMap<>();
		Map<Integer, String> widgetSignature = new HashMap<>();
		Set<Integer> widgetEmitted = new HashSet<>();
		Integer lastAnimation = null;
		int lastAnimationTick = -1000000;
		String lastSpam = null;
		int lastSpamTick = -1000000;
		Map<String, String> startingInventory = new LinkedHashMap<>();

		JsonObject session = null;
		// No manual markers required: pre-scan for them (for auto-headings)
		// and for the first NPC talked to (for the auto-title).
		boolean hasMarkers = false;
		String firstTalkName = null;
		for (JsonObject e : events)
		{
			String t = str(e, "type");
			if ("marker".equals(t))
			{
				hasMarkers = true;
			}
			else if ("menu_entry_clicked".equals(t) && firstTalkName == null
				&& str(e, "option").toLowerCase().startsWith("talk")
				&& !str(e, "npcName").isEmpty())
			{
				firstTalkName = str(e, "npcName");
			}
		}
		Set<String> autoTalkSeen = new HashSet<>();
		// Login syncs ~7k varps within the first 2 ticks; keep them out of
		// the timeline (they still seed the appendix first-values).
		int burstUntilTick = Integer.MIN_VALUE;
		for (JsonObject e : events)
		{
			String type = str(e, "type");
			int tick = intVal(e, "tick", 0);
			Pt pos = pt(e, "pos");

			if ("player_move".equals(type))
			{
				Pt frm = pt(e, "from");
				Pt to = pt(e, "to");
				if (isTeleport(frm, to) && !walkRun.isEmpty())
				{
					flushWalk(walkRun, timeline, skeleton);
				}
				if (isTeleport(frm, to))
				{
					timeline.add("- [t" + tick + "] TELEPORT " + fmt(frm) + " -> " + fmt(to));
					skeleton.add("- [ ] Teleport to " + fmt(to));
				}
				else
				{
					walkRun.add(e);
				}
				continue;
			}

			flushWalk(walkRun, timeline, skeleton);

			switch (type)
			{
				case "session_start":
					session = e;
					burstUntilTick = tick + 5;
					timeline.add("- [t" + tick + "] SESSION START objective='" + str(e, "objective")
						+ "' world=" + intVal(e, "world", 0) + " revision=" + intVal(e, "revision", 0)
						+ " player='" + str(e, "player") + "' at " + fmt(pos));
					break;
				case "session_stop":
					timeline.add("- [t" + tick + "] SESSION STOP reason='" + str(e, "reason")
						+ "' recorded_events=" + longVal(e, "events", 0));
					break;
				case "logged_in":
					burstUntilTick = tick + 5;
					timeline.add("- [t" + tick + "] LOGGED IN world=" + intVal(e, "world", 0) + " at " + fmt(pos));
					break;
				case "player_identified":
					timeline.add("- [t" + tick + "] PLAYER " + str(e, "player"));
					break;
				case "marker":
				{
					String label = strip(str(e, "label"));
					if (label.isEmpty())
					{
						label = "marker";
					}
					timeline.add("- [t" + tick + "] **MARKER: " + label + "** @ " + fmt(pos));
					skeleton.add("\n### Step: " + label + "\n- [ ] _(marker at t" + tick + ", " + fmt(pos) + ")_");
					break;
				}
				case "container_snapshot":
				{
					String container = containerLabel(e);
					List<String> parts = new ArrayList<>();
					for (JsonObject item : arrayObjects(e, "items"))
					{
						if (intVal(item, "itemId", 0) > 0)
						{
							parts.add(itemPart(item));
						}
					}
					startingInventory.putIfAbsent(container, parts.isEmpty() ? "(empty)" : String.join(", ", parts));
					timeline.add("- [t" + tick + "] " + container + " snapshot: "
						+ (parts.isEmpty() ? "(empty)" : String.join(", ", parts)));
					break;
				}
				case "inventory_delta":
				{
					Map<Integer, Integer> net = inventoryNet(arrayObjects(e, "deltas"), itemNames);
					if (net.isEmpty())
					{
						bump(suppressed, "inventory_net_zero");
						break;
					}
					List<String> parts = new ArrayList<>();
					for (Map.Entry<Integer, Integer> en : net.entrySet())
					{
						parts.add(deltaPart(en.getKey(), en.getValue(), itemNames));
					}
					String joined = String.join(", ", parts);
					timeline.add("- [t" + tick + "] " + containerLabel(e) + ": " + joined);
					skeleton.add("- [ ] Inventory (" + containerLabel(e) + "): " + joined);
					break;
				}
				case "varbit_changed":
				case "varp_changed":
				{
					String kind = "varbit_changed".equals(type) ? "varbit" : "varp";
					int id = intVal(e, kind.equals("varbit") ? "varbitId" : "varpId", -1);
					String key = kind + ":" + id;
					long prev = e.has("prevValue") ? longVal(e, "prevValue", 0)
						: varPrev.getOrDefault(key, Long.MIN_VALUE);
					long cur = longVal(e, "value", 0);
					varPrev.put(key, cur);
					if (tick <= burstUntilTick)
					{
						bump(suppressed, "login_var_burst");
						break;
					}
					VarRec rec = vars.get(key);
					if (rec != null && rec.changes > VAR_THRESHOLD)
					{
						bump(suppressed, "noisy_var_inline");
						break;
					}
					String prevTxt = prev == Long.MIN_VALUE ? "?" : Long.toString(prev);
					timeline.add("- [t" + tick + "] " + kind.toUpperCase() + " " + id + ": " + prevTxt + " -> " + cur);
					skeleton.add("- [ ] Wait for " + kind + " " + id + " == " + cur + " (was " + prevTxt + ")");
					break;
				}
				case "menu_entry_clicked":
				{
					String option = strip(str(e, "option"));
					String target = strip(str(e, "target"));
					if (option.equalsIgnoreCase("Walk here") || "WALK".equals(str(e, "action")))
					{
						bump(suppressed, "walk_clicks");
						break;
					}
					List<String> details = new ArrayList<>();
					int npcId = intVal(e, "npcId", 0);
					if (npcId > 0)
					{
						details.add("npcId=" + npcId);
					}
					int itemId = intVal(e, "itemId", 0);
					if (itemId > 0)
					{
						String nm = str(e, "itemName");
						if (nm.isEmpty())
						{
							nm = itemNames.getOrDefault(itemId, "?");
						}
						details.add("itemId=" + itemId + " '" + nm + "'");
					}
					if (e.has("widgetGroup"))
					{
						details.add("widget " + intVal(e, "widgetGroup", 0) + "/" + intVal(e, "widgetChild", 0));
					}
					if (npcId == 0 && intVal(e, "identifier", 0) != 0)
					{
						details.add("identifier=" + intVal(e, "identifier", 0));
					}
					Pt npcPos = pt(e, "npcPos");
					if (npcPos != null)
					{
						details.add("target at " + npcPos.fmt());
					}
					String det = details.isEmpty() ? "" : " (" + String.join(", ", details) + ")";
					timeline.add("- [t" + tick + "] ACTION `" + option + "` on `" + target + "`" + det + " @ " + fmt(pos));
					if (!hasMarkers && option.toLowerCase().startsWith("talk"))
					{
						String who = npcId > 0 ? "npc:" + npcId : target;
						if (autoTalkSeen.add(who))
						{
							String whoName = target.isEmpty() ? str(e, "npcName") : target;
							skeleton.add("\n### Talk to " + whoName + "\n");
						}
					}
					StringBuilder skel = new StringBuilder("- [ ] `" + option + "` on `" + target + "`");
					if (npcId > 0)
					{
						skel.append(" [npcId=").append(npcId).append("]");
					}
					if (e.has("widgetGroup"))
					{
						skel.append(" [widget ").append(intVal(e, "widgetGroup", 0)).append("/").append(intVal(e, "widgetChild", 0)).append("]");
					}
					if (itemId > 0)
					{
						skel.append(" [itemId=").append(itemId).append("]");
					}
					skeleton.add(skel.toString());
					break;
				}
				case "widget_loaded":
				{
					int group = intVal(e, "groupId", 0);
					LinkedHashSet<String> display = new LinkedHashSet<>();
					for (JsonObject w : arrayObjects(e, "widgets"))
					{
						String text = strip(str(w, "text"));
						if (!text.isEmpty())
						{
							display.add("\"" + text + "\"");
						}
						else if (intVal(w, "itemId", 0) > 0)
						{
							display.add(str(w, "itemName") + " x" + intVal(w, "itemQty", 0) + " (item " + intVal(w, "itemId", 0) + ")");
						}
					}
					List<String> displayList = new ArrayList<>(display);
					String signature = group + ":" + String.join("\u0001", displayList.subList(0, Math.min(12, displayList.size())));
					if (displayList.isEmpty() || signature.equals(widgetSignature.get(group)))
					{
						bump(suppressed, "widget_repeat");
						break;
					}
					widgetSignature.put(group, signature);
					widgetEmitted.add(group);
					String shown = String.join(" | ", displayList.subList(0, Math.min(10, displayList.size())));
					if (displayList.size() > 10)
					{
						shown += " | ... (+" + (displayList.size() - 10) + " more)";
					}
					timeline.add("- [t" + tick + "] WIDGET " + group + " loaded: " + shown);
					skeleton.add("- [ ] Widget " + group + " open; choose: " + displayList.get(0));
					break;
				}
				case "widget_closed":
				{
					int group = intVal(e, "groupId", 0);
					if (widgetEmitted.contains(group))
					{
						timeline.add("- [t" + tick + "] WIDGET " + group + " closed");
						widgetEmitted.remove(group);
					}
					else
					{
						bump(suppressed, "widget_closed_quiet");
					}
					break;
				}
				case "npc_spawned":
				case "npc_despawned":
				{
					Pt anchor = pt(e, "npcPos");
					if (anchor == null)
					{
						anchor = pos;
					}
					if (anchor != null && pos != null && chebyshev(anchor, pos, true) > NEAR_DIST)
					{
						bump(suppressed, "far_npc_spawns");
						break;
					}
					String verb = type.endsWith("spawned") ? "NPC spawned" : "NPC despawned";
					timeline.add("- [t" + tick + "] " + verb + ": '" + str(e, "name") + "' id=" + intVal(e, "npcId", 0)
						+ " lvl=" + intVal(e, "combatLevel", 0) + " @ " + fmt(anchor));
					break;
				}
				case "object_spawned":
				case "object_despawned":
				{
					Pt anchor = pt(e, "objectPos");
					if (anchor == null)
					{
						anchor = pos;
					}
					if (anchor != null && pos != null && chebyshev(anchor, pos, true) > NEAR_DIST)
					{
						bump(suppressed, "far_object_spawns");
						break;
					}
					String verb = type.endsWith("spawned") ? "OBJECT spawned" : "OBJECT despawned";
					timeline.add("- [t" + tick + "] " + verb + ": '" + str(e, "name") + "' id=" + intVal(e, "objectId", 0) + " @ " + fmt(anchor));
					break;
				}
				case "ground_item_spawned":
				case "ground_item_despawned":
				{
					boolean spawned = type.endsWith("spawned");
					Pt at = pt(e, "itemPos");
					if (at == null)
					{
						at = pos;
					}
					timeline.add("- [t" + tick + "] " + (spawned ? "GROUND +" : "GROUND -") + " " + intVal(e, "qty", 0)
						+ "x " + str(e, "itemName") + " (" + intVal(e, "itemId", 0) + ") @ " + fmt(at));
					// No skeleton step: a spawn is not a pickup. Actual takes
					// appear as menu actions / inventory deltas already.
					break;
				}
				case "chat":
				{
					String msg = strip(str(e, "message"));
					String ctype = str(e, "chatType");
					if ("SPAM".equals(ctype) && msg.equals(lastSpam) && tick - lastSpamTick <= 20)
					{
						bump(suppressed, "spam_repeats");
						lastSpamTick = tick;
						break;
					}
					if ("SPAM".equals(ctype))
					{
						lastSpam = msg;
						lastSpamTick = tick;
					}
					String name = strip(str(e, "name"));
					timeline.add("- [t" + tick + "] CHAT [" + ctype + "] " + (name.isEmpty() ? "" : name + ": ") + msg);
					if ("GAMEMESSAGE".equals(ctype) && !msg.startsWith("[Quest Recorder]"))
					{
						skeleton.add("- [ ] Expect game message: \"" + msg + "\"");
					}
					break;
				}
				case "animation_changed":
				{
					int anim = intVal(e, "animation", 0);
					if (lastAnimation != null && lastAnimation == anim && tick - lastAnimationTick < 15)
					{
						bump(suppressed, "animation_repeats");
						break;
					}
					lastAnimation = anim;
					lastAnimationTick = tick;
					timeline.add("- [t" + tick + "] ANIMATION " + anim);
					break;
				}
				case "interacting_changed":
				{
					if (!e.has("target") || e.get("target").isJsonNull() || "none".equals(str(e, "target")))
					{
						timeline.add("- [t" + tick + "] INTERACTING none");
					}
					else if (e.get("target").isJsonObject())
					{
						JsonObject target = e.getAsJsonObject("target");
						String det = target.has("npcId") ? " id=" + intVal(target, "npcId", 0) : "";
						timeline.add("- [t" + tick + "] INTERACTING " + str(target, "kind") + " '" + str(target, "name") + "'" + det + " @ " + fmt(pt(target, "pos")));
					}
					break;
				}
				case "stat_changed":
				{
					String skill = str(e, "skill");
					int level = intVal(e, "level", 0);
					Integer prevLevel = skillLevel.get(skill);
					if (prevLevel != null && prevLevel != level)
					{
						timeline.add("- [t" + tick + "] SKILL " + skill + " level " + prevLevel + " -> " + level + " (xp " + intVal(e, "xp", 0) + ")");
						skeleton.add("- [ ] Reach " + skill + " level " + level);
					}
					skillLevel.put(skill, level);
					break;
				}
				case "tick_snapshot":
					bump(suppressed, "tick_snapshots");
					break;
				default:
					bump(suppressed, "unknown:" + type);
					break;
			}
		}
		flushWalk(walkRun, timeline, skeleton);

		return assemble(events, badLines, sourceName, session, firstTalkName, timeline, skeleton,
			vars, items, npcs, objects, skills, typeCounts, suppressed, startingInventory);
	}

	private static void collectStats(JsonObject e, String type,
		Map<String, VarRec> vars, Map<Integer, NamedRec> items,
		Map<Integer, NamedRec> npcs, Map<Integer, NamedRec> objects,
		Map<String, long[]> skills)
	{
		switch (type)
		{
			case "varbit_changed":
			case "varp_changed":
			{
				String kind = "varbit_changed".equals(type) ? "varbit" : "varp";
				int id = intVal(e, kind.equals("varbit") ? "varbitId" : "varpId", -1);
				String key = kind + ":" + id;
				VarRec rec = vars.get(key);
				if (rec == null)
				{
					rec = new VarRec();
					rec.kind = kind;
					rec.id = id;
					rec.first = longVal(e, "value", 0);
					rec.firstTick = intVal(e, "tick", 0);
					vars.put(key, rec);
				}
				rec.changes++;
				rec.last = longVal(e, "value", 0);
				rec.lastTick = intVal(e, "tick", 0);
				break;
			}
			case "inventory_delta":
				for (JsonObject d : arrayObjects(e, "deltas"))
				{
					itemRef(items, intVal(d, "itemId", 0), str(d, "itemName"));
					itemRef(items, intVal(d, "prevItemId", 0), str(d, "prevItemName"));
				}
				break;
			case "container_snapshot":
				for (JsonObject d : arrayObjects(e, "items"))
				{
					itemRef(items, intVal(d, "itemId", 0), str(d, "itemName"));
				}
				break;
			case "ground_item_spawned":
			case "ground_item_despawned":
				itemRef(items, intVal(e, "itemId", 0), str(e, "itemName"));
				break;
			case "menu_entry_clicked":
				itemRef(items, intVal(e, "itemId", 0), str(e, "itemName"));
				itemRef(items, intVal(e, "widgetItemId", 0), "");
				if (intVal(e, "npcId", 0) > 0)
				{
					namedRef(npcs, intVal(e, "npcId", 0), str(e, "npcName"));
				}
				break;
			case "npc_spawned":
			case "npc_despawned":
			{
				NamedRec rec = namedRef(npcs, intVal(e, "npcId", 0), str(e, "name"));
				if (rec != null)
				{
					if (rec.level < 0 && e.has("combatLevel"))
					{
						rec.level = intVal(e, "combatLevel", 0);
					}
					if ("npc_spawned".equals(type))
					{
						rec.count++;
					}
				}
				break;
			}
			case "object_spawned":
			case "object_despawned":
			{
				NamedRec rec = namedRef(objects, intVal(e, "objectId", 0), str(e, "name"));
				if (rec != null && "object_spawned".equals(type))
				{
					rec.count++;
				}
				break;
			}
			case "widget_loaded":
				for (JsonObject w : arrayObjects(e, "widgets"))
				{
					itemRef(items, intVal(w, "itemId", 0), str(w, "itemName"));
				}
				break;
			case "stat_changed":
			{
				String skill = str(e, "skill");
				long[] rec = skills.get(skill);
				if (rec == null)
				{
					skills.put(skill, new long[]{intVal(e, "level", 0), intVal(e, "level", 0),
						intVal(e, "xp", 0), intVal(e, "xp", 0)});
				}
				else
				{
					rec[1] = intVal(e, "level", 0);
					rec[3] = intVal(e, "xp", 0);
				}
				break;
			}
			default:
				break;
		}
	}

	private static void itemRef(Map<Integer, NamedRec> items, int itemId, String name)
	{
		if (itemId <= 0)
		{
			return;
		}
		NamedRec rec = items.computeIfAbsent(itemId, k -> new NamedRec());
		if (rec.name.isEmpty() && name != null && !name.isEmpty())
		{
			rec.name = name;
		}
		rec.count++;
	}

	private static NamedRec namedRef(Map<Integer, NamedRec> map, int id, String name)
	{
		if (id <= 0)
		{
			return null;
		}
		NamedRec rec = map.computeIfAbsent(id, k -> new NamedRec());
		if (rec.name.isEmpty() && name != null && !name.isEmpty())
		{
			rec.name = name;
		}
		return rec;
	}

	private static void flushWalk(List<JsonObject> walkRun, List<String> timeline, List<String> skeleton)
	{
		if (walkRun.isEmpty())
		{
			return;
		}
		Pt start = pt(walkRun.get(0), "from");
		Pt end = pt(walkRun.get(walkRun.size() - 1), "to");
		int t0 = intVal(walkRun.get(0), "tick", 0);
		int t1 = intVal(walkRun.get(walkRun.size() - 1), "tick", 0);
		List<Integer> regions = new ArrayList<>();
		for (JsonObject m : walkRun)
		{
			for (String key : new String[]{"from", "to"})
			{
				Pt p = pt(m, key);
				if (p != null && !regions.contains(p.region))
				{
					regions.add(p.region);
				}
			}
		}
		String regionTxt = regions.size() > 1 ? " regions " + regions.get(0) + " -> " + regions.get(regions.size() - 1) : "";
		timeline.add("- [t" + t0 + "-" + t1 + "] Walk " + fmt(start) + " -> " + fmt(end)
			+ " (" + (t1 - t0 + 1) + " ticks)" + regionTxt);
		skeleton.add("- [ ] Walk to " + fmt(end));
		walkRun.clear();
	}

	private static boolean isTeleport(Pt frm, Pt to)
	{
		if (frm == null || to == null)
		{
			return false;
		}
		if (chebyshev(frm, to, false) > TELEPORT_DISTANCE)
		{
			return true;
		}
		return Math.abs(frm.plane - to.plane) > 1;
	}

	private static Map<Integer, Integer> inventoryNet(List<JsonObject> deltas, Map<Integer, String> itemNames)
	{
		Map<Integer, Integer> net = new LinkedHashMap<>();
		for (JsonObject d : deltas)
		{
			int prevId = intVal(d, "prevItemId", 0);
			int prevQty = intVal(d, "prevQty", 0);
			int curId = intVal(d, "itemId", 0);
			int curQty = intVal(d, "qty", 0);
			if (prevId > 0 && prevId == curId)
			{
				net.merge(curId, curQty - prevQty, Integer::sum);
				putName(itemNames, curId, str(d, "itemName"));
			}
			else
			{
				if (prevId > 0)
				{
					net.merge(prevId, -prevQty, Integer::sum);
					putName(itemNames, prevId, str(d, "prevItemName"));
				}
				if (curId > 0)
				{
					net.merge(curId, curQty, Integer::sum);
					putName(itemNames, curId, str(d, "itemName"));
				}
			}
		}
		net.values().removeIf(q -> q == 0);
		return net;
	}

	private static void putName(Map<Integer, String> names, int id, String name)
	{
		if (name != null && !name.isEmpty())
		{
			names.putIfAbsent(id, name);
		}
	}

	private static String assemble(List<JsonObject> events, int badLines, String sourceName,
		JsonObject session, String firstTalkName, List<String> timeline, List<String> skeleton,
		Map<String, VarRec> vars, Map<Integer, NamedRec> items,
		Map<Integer, NamedRec> npcs, Map<Integer, NamedRec> objects,
		Map<String, long[]> skills, Map<String, Integer> typeCounts,
		Map<String, Integer> suppressed, Map<String, String> startingInventory)
	{
		String objective = session != null ? str(session, "objective") : stripExtension(sourceName);
		if (objective.isEmpty() || objective.equals("recording") || objective.equals("objective"))
		{
			objective = firstTalkName != null && !firstTalkName.isEmpty()
				? "Recording — first talked to " + firstTalkName
				: "Recording";
		}
		int firstTick = events.isEmpty() ? 0 : intVal(events.get(0), "tick", 0);
		int lastTick = events.isEmpty() ? 0 : intVal(events.get(events.size() - 1), "tick", 0);
		long durationSec = Math.max(0, (long) (lastTick - firstTick) * 6 / 10);
		Pt startPos = null;
		Pt endPos = null;
		for (JsonObject e : events)
		{
			Pt p = pt(e, "pos");
			if (p != null)
			{
				if (startPos == null)
				{
					startPos = p;
				}
				endPos = p;
			}
		}

		StringBuilder out = new StringBuilder();
		out.append("# Objective draft: ").append(objective).append("\n\n");
		out.append("- Source trace: `").append(sourceName).append("` (").append(events.size()).append(" events");
		if (badLines > 0)
		{
			out.append(", ").append(badLines).append(" unparseable line(s) skipped");
		}
		out.append(")\n");
		out.append("- World: ").append(session != null ? intVal(session, "world", 0) : 0)
			.append("  Revision: ").append(session != null ? intVal(session, "revision", 0) : 0).append("\n");
		String playerName = session != null ? str(session, "player") : "";
		if (playerName.isEmpty())
		{
			// Session may start the instant login completes, before the
			// local player name is available; the logged_in event has it.
			for (JsonObject ev : events)
			{
				if (("logged_in".equals(str(ev, "type")) || "player_identified".equals(str(ev, "type")))
					&& !str(ev, "player").isEmpty())
				{
					playerName = str(ev, "player");
					break;
				}
			}
		}
		out.append("- Player: ").append(playerName).append("\n");
		out.append("- Duration: ~").append(durationSec / 60).append("m ")
			.append(String.format("%02d", durationSec % 60)).append("s (").append(lastTick - firstTick).append(" ticks)\n");
		out.append("- Start: ").append(fmt(startPos)).append("  End: ").append(fmt(endPos)).append("\n");
		if (session != null && !events.isEmpty())
		{
			out.append("- Started (wall clock): ").append(str(events.get(0), "t")).append("\n");
		}
		out.append("\n");

		if (!startingInventory.isEmpty())
		{
			out.append("## Starting inventory / equipment\n\n");
			for (Map.Entry<String, String> en : startingInventory.entrySet())
			{
				out.append("- **").append(en.getKey()).append("**: ").append(en.getValue()).append("\n");
			}
			out.append("\n");
		}

		out.append("## Timeline (condensed)\n\n");
		if (timeline.isEmpty())
		{
			out.append("_(no timeline events)_\n");
		}
		else
		{
			for (String line : timeline)
			{
				out.append(line).append("\n");
			}
		}
		out.append("\n## Bot objective skeleton\n\n");
		out.append("_Generated from markers/actions above. Edit freely; treat IDs as\n");
		out.append("live-game values that may need mapping to RSMod constants by name._\n\n");
		if (skeleton.isEmpty())
		{
			out.append("_(nothing extracted — check the trace contains menu clicks / markers)_\n");
		}
		else
		{
			for (String line : skeleton)
			{
				out.append(line).append("\n");
			}
		}
		out.append("\n## Appendix: varps / varbits\n\n");
		out.append("_IDs changing more than ").append(VAR_THRESHOLD).append(" times are marked noisy and hidden from the timeline._\n\n");
		out.append("| Kind | ID | Changes | First | Last | First tick | Last tick | Noisy |\n");
		out.append("|---|---|---|---|---|---|---|---|\n");
		List<VarRec> varList = new ArrayList<>(vars.values());
		varList.sort(Comparator.comparingInt((VarRec r) -> -r.changes).thenComparing(r -> r.kind).thenComparingInt(r -> r.id));
		if (varList.isEmpty())
		{
			out.append("| _(none)_ | | | | | | | |\n");
		}
		for (VarRec r : varList)
		{
			out.append("| ").append(r.kind).append(" | ").append(r.id).append(" | ").append(r.changes)
				.append(" | ").append(r.first).append(" | ").append(r.last)
				.append(" | ").append(r.firstTick).append(" | ").append(r.lastTick)
				.append(" | ").append(r.changes > VAR_THRESHOLD ? "yes" : "").append(" |\n");
		}
		out.append("\n## Appendix: items seen\n\n");
		out.append("| Item ID | Name | References |\n|---|---|---|\n");
		if (items.isEmpty())
		{
			out.append("| _(none)_ | | |\n");
		}
		for (Integer id : sortedKeys(items))
		{
			NamedRec r = items.get(id);
			out.append("| ").append(id).append(" | ").append(r.name.isEmpty() ? "?" : r.name).append(" | ").append(r.count).append(" |\n");
		}
		out.append("\n## Appendix: NPCs seen\n\n");
		out.append("| NPC ID | Name | Combat level | Spawns |\n|---|---|---|---|\n");
		if (npcs.isEmpty())
		{
			out.append("| _(none)_ | | | |\n");
		}
		for (Integer id : sortedKeys(npcs))
		{
			NamedRec r = npcs.get(id);
			out.append("| ").append(id).append(" | ").append(r.name.isEmpty() ? "?" : r.name)
				.append(" | ").append(r.level < 0 ? "?" : r.level).append(" | ").append(r.count).append(" |\n");
		}
		out.append("\n## Appendix: objects seen\n\n");
		out.append("| Object ID | Name | Spawns |\n|---|---|---|\n");
		if (objects.isEmpty())
		{
			out.append("| _(none)_ | | |\n");
		}
		for (Integer id : sortedKeys(objects))
		{
			NamedRec r = objects.get(id);
			out.append("| ").append(id).append(" | ").append(r.name.isEmpty() ? "?" : r.name).append(" | ").append(r.count).append(" |\n");
		}
		out.append("\n## Appendix: skills\n\n");
		out.append("| Skill | Level | XP |\n|---|---|---|\n");
		if (skills.isEmpty())
		{
			out.append("| _(none)_ | | |\n");
		}
		for (String skill : new TreeMap<>(skills).keySet())
		{
			long[] r = skills.get(skill);
			String lvl = r[0] != r[1] ? r[0] + " -> " + r[1] : Long.toString(r[1]);
			String xp = r[2] != r[3] ? r[2] + " -> " + r[3] + " (+" + (r[3] - r[2]) + ")" : Long.toString(r[3]);
			out.append("| ").append(skill).append(" | ").append(lvl).append(" | ").append(xp).append(" |\n");
		}
		out.append("\n## Notes\n\n");
		List<String> counts = new ArrayList<>();
		for (Map.Entry<String, Integer> en : typeCounts.entrySet())
		{
			counts.add(en.getKey() + "=" + en.getValue());
		}
		out.append("- Event counts by type: ").append(String.join(", ", counts)).append("\n");
		if (!suppressed.isEmpty())
		{
			List<String> parts = new ArrayList<>();
			for (Map.Entry<String, Integer> en : suppressed.entrySet())
			{
				parts.add(en.getKey() + "=" + en.getValue());
			}
			out.append("- Suppressed from timeline: ").append(String.join(", ", parts)).append("\n");
		}
		out.append("- `t<tick>` is the client tick count (1 tick = 0.6s game time).\n");
		out.append("- Coordinates are world points (x, y, plane); region changes are noted on walks.\n");
		return out.toString();
	}

	private static List<Integer> sortedKeys(Map<Integer, NamedRec> map)
	{
		List<Integer> keys = new ArrayList<>(map.keySet());
		keys.sort(Integer::compareTo);
		return keys;
	}

	private static String stripExtension(String name)
	{
		int dot = name.lastIndexOf('.');
		return dot > 0 ? name.substring(0, dot) : name;
	}

	private static String containerLabel(JsonObject e)
	{
		String container = str(e, "container");
		return container.isEmpty() ? "container " + intVal(e, "containerId", 0) : container;
	}

	private static String itemPart(JsonObject item)
	{
		String name = str(item, "itemName");
		return intVal(item, "qty", 0) + "x " + (name.isEmpty() ? "?" : name) + " (" + intVal(item, "itemId", 0) + ")";
	}

	private static String deltaPart(int itemId, int netQty, Map<Integer, String> itemNames)
	{
		String name = itemNames.getOrDefault(itemId, "?");
		return (netQty > 0 ? "+" : "") + netQty + "x " + name + " (" + itemId + ")";
	}

	private static void bump(Map<String, Integer> map, String key)
	{
		map.merge(key, 1, Integer::sum);
	}

	// -- JSON accessors ------------------------------------------------------------

	static String str(JsonObject o, String key)
	{
		try
		{
			if (o == null || !o.has(key) || o.get(key).isJsonNull())
			{
				return "";
			}
			JsonElement el = o.get(key);
			return el.isJsonPrimitive() ? el.getAsString() : "";
		}
		catch (Exception ex)
		{
			return "";
		}
	}

	static int intVal(JsonObject o, String key, int def)
	{
		try
		{
			return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsInt() : def;
		}
		catch (Exception ex)
		{
			return def;
		}
	}

	static long longVal(JsonObject o, String key, long def)
	{
		try
		{
			return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsLong() : def;
		}
		catch (Exception ex)
		{
			return def;
		}
	}

	static Pt pt(JsonObject o, String key)
	{
		try
		{
			if (o == null || !o.has(key) || !o.get(key).isJsonObject())
			{
				return null;
			}
			JsonObject p = o.getAsJsonObject(key);
			Pt pt = new Pt();
			pt.x = intVal(p, "x", 0);
			pt.y = intVal(p, "y", 0);
			pt.plane = intVal(p, "plane", 0);
			pt.region = intVal(p, "region", 0);
			return pt;
		}
		catch (Exception ex)
		{
			return null;
		}
	}

	static String fmt(Pt p)
	{
		return p == null ? "?" : p.fmt();
	}

	static List<JsonObject> arrayObjects(JsonObject o, String key)
	{
		List<JsonObject> out = new ArrayList<>();
		try
		{
			if (o != null && o.has(key) && o.get(key).isJsonArray())
			{
				for (JsonElement el : o.getAsJsonArray(key))
				{
					if (el.isJsonObject())
					{
						out.add(el.getAsJsonObject());
					}
				}
			}
		}
		catch (Exception ignored)
		{
		}
		return out;
	}

	static int chebyshev(Pt a, Pt b, boolean planeSensitive)
	{
		if (a == null || b == null)
		{
			return 0;
		}
		if (planeSensitive && a.plane != b.plane)
		{
			return Integer.MAX_VALUE / 2;
		}
		return Math.max(Math.abs(a.x - b.x), Math.abs(a.y - b.y));
	}

	static String strip(String s)
	{
		return s == null ? "" : Text.removeTags(s).trim();
	}
}

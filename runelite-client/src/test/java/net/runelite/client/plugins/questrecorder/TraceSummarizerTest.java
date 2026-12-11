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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TraceSummarizerTest
{
	private static JsonObject pt(int x, int y, int plane)
	{
		JsonObject p = new JsonObject();
		p.addProperty("x", x);
		p.addProperty("y", y);
		p.addProperty("plane", plane);
		p.addProperty("region", 12883);
		return p;
	}

	private static JsonObject ev(String type, int tick, int x, int y, int plane)
	{
		JsonObject e = new JsonObject();
		e.addProperty("type", type);
		e.addProperty("tick", tick);
		e.add("pos", pt(x, y, plane));
		return e;
	}

	private static JsonObject move(int tick, int[] from, int[] to)
	{
		JsonObject e = ev("player_move", tick, to[0], to[1], to[2]);
		e.add("from", pt(from[0], from[1], from[2]));
		e.add("to", pt(to[0], to[1], to[2]));
		return e;
	}

	@Test
	public void testWalkStairsAndMarker()
	{
		List<JsonObject> events = new ArrayList<>();
		JsonObject start = ev("session_start", 0, 3200, 3200, 0);
		start.addProperty("objective", "Test");
		start.addProperty("world", 301);
		start.addProperty("player", "Tester");
		events.add(start);
		events.add(move(1, new int[]{3200, 3200, 0}, new int[]{3201, 3200, 0}));
		// Stair climb: plane +1 over a couple of tiles is a walk, not a teleport.
		events.add(move(2, new int[]{3201, 3200, 0}, new int[]{3201, 3202, 1}));
		JsonObject marker = ev("marker", 5, 3201, 3202, 1);
		marker.addProperty("label", "talk to Cook");
		events.add(marker);
		// Real teleport: many tiles in one tick.
		events.add(move(9, new int[]{3201, 3202, 1}, new int[]{3222, 3218, 0}));

		String out = TraceSummarizer.summarize(events, 0, "trace.jsonl");
		assertTrue(out.contains("Walk (3200, 3200, 0) -> (3201, 3202, 1) (2 ticks)"));
		assertFalse(out.split("## Appendix")[0].contains("Walk (3200, 3200, 0) -> (3201, 3202, 1) (2 ticks)\n- [t9] Walk"));
		assertTrue(out.contains("TELEPORT (3201, 3202, 1) -> (3222, 3218, 0)"));
		assertTrue(out.contains("**MARKER: talk to Cook** @ (3201, 3202, 1)"));
		assertTrue(out.contains("### Step: talk to Cook"));
		assertTrue(out.contains("- [ ] Teleport to (3222, 3218, 0)"));
	}

	@Test
	public void testNoisyVarHiddenFromTimeline()
	{
		List<JsonObject> events = new ArrayList<>();
		events.add(ev("session_start", 0, 0, 0, 0));
		for (int i = 0; i < 45; i++)
		{
			JsonObject v = ev("varp_changed", i + 1, 0, 0, 0);
			v.addProperty("varpId", 10);
			v.addProperty("varbitId", -1);
			v.addProperty("value", i % 2);
			events.add(v);
		}
		JsonObject quiet = ev("varbit_changed", 60, 0, 0, 0);
		quiet.addProperty("varpId", 7);
		quiet.addProperty("varbitId", 123);
		quiet.addProperty("value", 2);
		quiet.addProperty("prevValue", 1);
		events.add(quiet);

		String out = TraceSummarizer.summarize(events, 0, "trace.jsonl");
		String timeline = out.split("## Appendix")[0];
		assertFalse(timeline.contains("VARP 10:"));
		assertTrue(timeline.contains("VARBIT 123: 1 -> 2"));
		assertTrue(out.contains("| varp | 10 | 45 |"));
	}

	@Test
	public void testLoginBurstSuppressedAndAutoTitle()
	{
		List<JsonObject> events = new ArrayList<>();
		JsonObject start = ev("session_start", 100, 0, 0, 0);
		start.addProperty("objective", "recording");
		events.add(start);
		// Login-sync varp burst within 2 ticks of session start.
		JsonObject burst = ev("varp_changed", 101, 0, 0, 0);
		burst.addProperty("varpId", 10);
		burst.addProperty("varbitId", -1);
		burst.addProperty("value", 5);
		burst.addProperty("prevValue", 0);
		events.add(burst);
		JsonObject talk = ev("menu_entry_clicked", 130, 3210, 3214, 0);
		talk.addProperty("option", "Talk-to");
		talk.addProperty("target", "Cook");
		talk.addProperty("npcId", 599);
		talk.addProperty("npcName", "Cook");
		talk.addProperty("identifier", 41);
		talk.addProperty("itemId", 0);
		events.add(talk);

		String out = TraceSummarizer.summarize(events, 0, "trace.jsonl");
		assertTrue(out.contains("# Objective draft: Recording — first talked to Cook"));
		assertFalse(out.split("## Appendix")[0].contains("VARP 10:"));
		assertTrue(out.contains("login_var_burst=1"));
		assertTrue(out.contains("### Talk to Cook"));
		assertTrue(out.contains("| varp | 10 | 1 | 5 | 5 |"));
	}

	@Test
	public void testGroundSpawnNotSkeletonTake()
	{
		List<JsonObject> events = new ArrayList<>();
		events.add(ev("session_start", 0, 3208, 3214, 0));
		JsonObject ground = ev("ground_item_spawned", 5, 3208, 3214, 0);
		ground.addProperty("itemId", 1935);
		ground.addProperty("itemName", "Jug");
		ground.addProperty("qty", 1);
		ground.add("itemPos", pt(3211, 3212, 0));
		events.add(ground);
		JsonObject chat = ev("chat", 6, 3208, 3214, 0);
		chat.addProperty("chatType", "GAMEMESSAGE");
		chat.addProperty("name", "");
		chat.addProperty("message", "[Quest Recorder] Recording 'T' -> sessions/x.jsonl");
		events.add(chat);

		String out = TraceSummarizer.summarize(events, 0, "trace.jsonl");
		String skeleton = out.split("## Appendix")[0].split("## Bot objective skeleton")[1];
		assertTrue(out.contains("GROUND + 1x Jug (1935)"));
		assertFalse(skeleton.contains("Take 1x Jug"));
		assertFalse(skeleton.contains("[Quest Recorder] Recording"));
	}

	@Test
	public void testInventoryAggregation()
	{
		List<JsonObject> events = new ArrayList<>();
		events.add(ev("session_start", 0, 0, 0, 0));
		JsonObject delta = ev("inventory_delta", 4, 0, 0, 0);
		delta.addProperty("container", "INVENTORY");
		JsonArray deltas = new JsonArray();
		JsonObject egg = new JsonObject();
		egg.addProperty("slot", 0);
		egg.addProperty("prevItemId", 0);
		egg.addProperty("prevQty", 0);
		egg.addProperty("itemId", 1944);
		egg.addProperty("qty", 1);
		egg.addProperty("itemName", "Egg");
		deltas.add(egg);
		JsonObject flour = new JsonObject();
		flour.addProperty("slot", 1);
		flour.addProperty("prevItemId", 1933);
		flour.addProperty("prevQty", 1);
		flour.addProperty("itemId", 0);
		flour.addProperty("qty", 0);
		flour.addProperty("prevItemName", "Flour");
		deltas.add(flour);
		delta.add("deltas", deltas);
		events.add(delta);

		String out = TraceSummarizer.summarize(events, 0, "trace.jsonl");
		assertTrue(out.contains("INVENTORY: +1x Egg (1944), -1x Flour (1933)"));
		assertEquals(1, out.split("## Bot objective skeleton")[0].split("INVENTORY: \\+1x Egg").length - 1);
	}
}

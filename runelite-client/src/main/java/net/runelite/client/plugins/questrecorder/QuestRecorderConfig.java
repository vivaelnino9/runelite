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

import java.awt.event.KeyEvent;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.Keybind;

@ConfigGroup("quest-recorder")
public interface QuestRecorderConfig extends Config
{
	@ConfigItem(
		keyName = "objectiveName",
		name = "Objective name",
		description = "Optional label for recordings, e.g. 'Cooks Assistant'. Leave blank (default): sessions are auto-named by timestamp and the draft title is inferred from the first NPC talked to."
	)
	default String objectiveName()
	{
		return "";
	}

	@ConfigItem(
		keyName = "autoStartOnLogin",
		name = "Auto-start on login",
		description = "Start recording automatically when the player logs in, and stop on logout. On by default: just play normally, recording happens by itself. The panel buttons remain as a manual override."
	)
	default boolean autoStartOnLogin()
	{
		return true;
	}

	@ConfigItem(
		keyName = "markerKeybind",
		name = "Marker hotkey",
		description = "Press this key while recording to drop a labelled marker (label taken from the panel's marker field) describing what you are about to do, e.g. 'buy shrimp from Gerrant'."
	)
	default Keybind markerKeybind()
	{
		return new Keybind(KeyEvent.VK_F8, 0);
	}

	@ConfigItem(
		keyName = "recordVarps",
		name = "Record varps/varbits",
		description = "Record VarPlayer and Varbit changes. These can be numerous; the summarizer collapses noisy ones."
	)
	default boolean recordVarps()
	{
		return true;
	}

	@ConfigItem(
		keyName = "ignoredVarIds",
		name = "Ignored varp/varbit ids",
		description = "Comma-separated varp/varbit ids to skip (noise reduction), e.g. '1234, 5678'. Applied to both varp and varbit ids."
	)
	default String ignoredVarIds()
	{
		return "";
	}

	@ConfigItem(
		keyName = "recordWidgetContents",
		name = "Record widget contents",
		description = "On widget load, record visible child texts/item ids. Captures dialogs, shops, banks and quest guides."
	)
	default boolean recordWidgetContents()
	{
		return true;
	}

	@ConfigItem(
		keyName = "recordSpawns",
		name = "Record NPC/object spawns",
		description = "Record NPC and game-object spawn/despawn events with ids and world locations."
	)
	default boolean recordSpawns()
	{
		return true;
	}

	@ConfigItem(
		keyName = "recordChat",
		name = "Record chat messages",
		description = "Record game/NPC/system chat lines (player public/clan/friend chat is never recorded)."
	)
	default boolean recordChat()
	{
		return true;
	}
}

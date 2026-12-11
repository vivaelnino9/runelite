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

import com.google.inject.Provides;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import javax.inject.Inject;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameObjectDespawned;
import net.runelite.api.events.GameObjectSpawned;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.InteractingChanged;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.ItemDespawned;
import net.runelite.api.events.ItemSpawned;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.events.WidgetClosed;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.input.KeyManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.HotkeyListener;
import net.runelite.client.util.Text;

/**
 * Quest Recorder: observes a manually-played session on a live official
 * account and writes a lossless event trace (varps/varbits, menu clicks,
 * widgets/dialogs, movement, inventory deltas, spawns, chat, stats).
 *
 * <p>This plugin is strictly read-only: it never injects input, packets or
 * menu entries. The human plays; the plugin only writes down what happened,
 * so a bot objective can later be implemented from the trace instead of
 * being discovered by trial-and-error in RSMod.</p>
 *
 * <p>Flow: {@code tools/summarize_trace.py trace.jsonl} condenses the raw
 * trace into a readable step-by-step draft skeleton for the bot objective.</p>
 */
@Slf4j
@PluginDescriptor(
	name = "Quest Recorder",
	description = "Records in-game events on a live account so bot objectives can be written from a real trace",
	tags = {"bot", "quest", "recorder", "developer"},
	internalName = "quest-recorder"
)
public class QuestRecorderPlugin extends Plugin
{
	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private QuestRecorderConfig config;

	@Inject
	private RecorderService recorder;

	@Inject
	private ClientToolbar clientToolbar;

	@Inject
	private KeyManager keyManager;

	@Inject
	private OverlayManager overlayManager;

	private QuestRecorderPanel panel;
	private QuestRecorderOverlay overlay;
	private NavigationButton navButton;
	private boolean wasLoggedIn;
	private Timer logoutTimer;

	/**
	 * Loading screens (doors, instanced areas) and world hops briefly leave
	 * LOGGED_IN. Only treat an exit as a real logout if the game state does
	 * not return to LOGGED_IN within this window, so one play session stays
	 * one trace file.
	 */
	private static final int LOGOUT_DEBOUNCE_MS = 15000;

	private final HotkeyListener markerHotkey = new HotkeyListener(() -> config.markerKeybind())
	{
		@Override
		public void hotkeyPressed()
		{
			String label = panel != null ? panel.getMarkerText() : "marker";
			clientThread.invokeLater(() -> addMarker(label));
		}
	};

	@Override
	protected void startUp()
	{
		recorder.setDirectorySupplier(() -> getPluginDirectory());
		recorder.applyConfig(config);
		keyManager.registerKeyListener(markerHotkey);
		if (overlay == null)
		{
			overlay = new QuestRecorderOverlay(recorder);
		}
		overlayManager.add(overlay);
		if (logoutTimer == null)
		{
			logoutTimer = new Timer(LOGOUT_DEBOUNCE_MS, e -> clientThread.invokeLater(() ->
			{
				if (client.getGameState() != GameState.LOGGED_IN)
				{
					wasLoggedIn = false;
					stopRecording("logout");
				}
			}));
			logoutTimer.setRepeats(false);
		}

		SwingUtilities.invokeLater(() ->
		{
			if (panel == null)
			{
				panel = new QuestRecorderPanel(
					recorder,
					objective -> clientThread.invokeLater(() -> startRecording(objective)),
					reason -> clientThread.invokeLater(() -> stopRecording(reason)),
					label -> clientThread.invokeLater(() -> addMarker(label)));
				panel.setObjectiveText(config.objectiveName());
			}
			if (navButton == null)
			{
				navButton = NavigationButton.builder()
					.tooltip("Quest Recorder")
					.icon(createIcon())
					.priority(8)
					.panel(panel)
					.build();
				clientToolbar.addNavigation(navButton);
			}
			panel.setObjectiveText(config.objectiveName());
			panel.refreshStatus();
		});

		if (config.autoStartOnLogin())
		{
			clientThread.invokeLater(() ->
			{
				if (client.getGameState() == GameState.LOGGED_IN)
				{
					wasLoggedIn = true;
					startRecording(currentObjective());
				}
			});
		}
		log.debug("Quest Recorder started");
	}

	@Override
	protected void shutDown()
	{
		if (logoutTimer != null)
		{
			logoutTimer.stop();
		}
		if (overlay != null)
		{
			overlayManager.remove(overlay);
		}
		keyManager.unregisterKeyListener(markerHotkey);
		stopRecording("plugin_disabled");
		recorder.shutdown();
		SwingUtilities.invokeLater(() ->
		{
			if (navButton != null)
			{
				clientToolbar.removeNavigation(navButton);
				navButton = null;
			}
		});
		log.debug("Quest Recorder stopped");
	}

	@Provides
	QuestRecorderConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(QuestRecorderConfig.class);
	}

	// -- session control (client thread) ------------------------------------

	private String currentObjective()
	{
		String fromPanel = panel != null ? panel.getObjectiveText() : null;
		if (fromPanel != null && !fromPanel.trim().isEmpty())
		{
			return fromPanel.trim();
		}
		return config.objectiveName();
	}

	private void startRecording(String objective)
	{
		if (recorder.isRecording())
		{
			return;
		}
		String name = (objective == null || objective.trim().isEmpty()) ? config.objectiveName() : objective.trim();
		recorder.start(name);
		announce("Recording '" + name + "' -> sessions/" + recorder.getCurrentFileName());
		refreshPanel();
	}

	private void stopRecording(String reason)
	{
		if (!recorder.isRecording())
		{
			return;
		}
		String file = recorder.getCurrentFileName();
		recorder.stop(reason);
		announce("Stopped (" + reason + ", " + recorder.getEventCount() + " events) -> sessions/" + file);
		// Draft generation runs on the recorder writer thread, after the
		// trace-close task; hop back to the client thread to announce it.
		recorder.summarizeAsync(mdPath -> clientThread.invokeLater(() ->
			announce(mdPath == null
				? "Summary draft generation failed (see client log)"
				: "Draft written next to the trace (.md with same base name)")));
		refreshPanel();
	}

	private void addMarker(String label)
	{
		if (!recorder.isRecording())
		{
			return;
		}
		String clean = label == null ? "" : Text.removeTags(label).trim();
		recorder.recordMarker(clean);
		announce("Marker: " + (clean.isEmpty() ? "(unlabeled)" : clean));
	}

	private void announce(String message)
	{
		try
		{
			client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", "[Quest Recorder] " + message, null);
		}
		catch (Exception ignored)
		{
		}
	}

	private void refreshPanel()
	{
		SwingUtilities.invokeLater(() ->
		{
			if (panel != null)
			{
				panel.refreshStatus();
			}
		});
	}

	private static BufferedImage createIcon()
	{
		BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = img.createGraphics();
		try
		{
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setColor(new java.awt.Color(0x8A6D3B));
			g.fillRoundRect(1, 1, 14, 14, 3, 3);
			g.setColor(java.awt.Color.WHITE);
			g.setFont(new java.awt.Font("SansSerif", java.awt.Font.BOLD, 9));
			g.drawString("Q", 4, 12);
		}
		finally
		{
			g.dispose();
		}
		return img;
	}

	// -- event subscriptions -------------------------------------------------

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if ("quest-recorder".equals(event.getGroup()))
		{
			recorder.applyConfig(config);
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOGGED_IN)
		{
			if (logoutTimer != null)
			{
				logoutTimer.stop();
			}
			wasLoggedIn = true;
			if (recorder.isRecording())
			{
				recorder.recordLoggedIn();
			}
			else if (config.autoStartOnLogin())
			{
				startRecording(currentObjective());
			}
		}
		else if (wasLoggedIn && recorder.isRecording())
		{
			// Transient exit (loading screen / world hop): start the
			// debounce; returning to LOGGED_IN above cancels the stop and
			// the same session continues in the same trace file.
			if (logoutTimer != null)
			{
				logoutTimer.restart();
			}
		}
	}

	@Subscribe
	public void onGameTick(GameTick event)
	{
		recorder.onGameTick();
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged event)
	{
		recorder.recordVarbitChanged(event);
	}

	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event)
	{
		recorder.recordMenuClicked(event);
	}

	@Subscribe
	public void onWidgetLoaded(WidgetLoaded event)
	{
		recorder.recordWidgetLoaded(event.getGroupId());
	}

	@Subscribe
	public void onWidgetClosed(WidgetClosed event)
	{
		recorder.recordWidgetClosed(event);
	}

	@Subscribe
	public void onNpcSpawned(NpcSpawned event)
	{
		recorder.recordNpc(event.getNpc(), true);
	}

	@Subscribe
	public void onNpcDespawned(NpcDespawned event)
	{
		recorder.recordNpc(event.getNpc(), false);
	}

	@Subscribe
	public void onGameObjectSpawned(GameObjectSpawned event)
	{
		recorder.recordGameObject(event.getGameObject(), true);
	}

	@Subscribe
	public void onGameObjectDespawned(GameObjectDespawned event)
	{
		recorder.recordGameObject(event.getGameObject(), false);
	}

	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged event)
	{
		recorder.recordContainerChanged(event);
	}

	@Subscribe
	public void onItemSpawned(ItemSpawned event)
	{
		recorder.recordGroundItem(event.getItem(),
			event.getTile() == null ? null : event.getTile().getWorldLocation(), true);
	}

	@Subscribe
	public void onItemDespawned(ItemDespawned event)
	{
		recorder.recordGroundItem(event.getItem(),
			event.getTile() == null ? null : event.getTile().getWorldLocation(), false);
	}

	@Subscribe
	public void onChatMessage(ChatMessage event)
	{
		recorder.recordChat(event);
	}

	@Subscribe
	public void onAnimationChanged(AnimationChanged event)
	{
		recorder.recordAnimationChanged(event);
	}

	@Subscribe
	public void onInteractingChanged(InteractingChanged event)
	{
		recorder.recordInteractingChanged(event);
	}

	@Subscribe
	public void onStatChanged(StatChanged event)
	{
		recorder.recordStatChanged(event);
	}
}

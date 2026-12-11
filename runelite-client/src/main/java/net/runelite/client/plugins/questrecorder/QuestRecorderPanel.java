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

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.Timer;
import net.runelite.client.ui.PluginPanel;

/**
 * Side panel: objective name, start/stop, marker label + button, and live
 * recording status. All callbacks route back to the plugin, which hops to
 * the client thread before touching recorder state.
 */
public class QuestRecorderPanel extends PluginPanel
{
	private final RecorderService recorder;
	private final Consumer<String> startRecording;
	private final Consumer<String> stopRecording;
	private final Consumer<String> addMarker;

	private final JTextField objectiveField = new JTextField(20);
	private final JTextField markerField = new JTextField("");
	private final JButton startStopButton = new JButton("Start recording");
	private final JButton markerButton = new JButton("Add marker");
	private final JTextArea statusArea = new JTextArea(6, 24);
	private final Timer statusTimer;

	QuestRecorderPanel(
		RecorderService recorder,
		Consumer<String> startRecording,
		Consumer<String> stopRecording,
		Consumer<String> addMarker)
	{
		this.recorder = recorder;
		this.startRecording = startRecording;
		this.stopRecording = stopRecording;
		this.addMarker = addMarker;

		setLayout(new BorderLayout());
		JPanel body = new JPanel();
		body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
		body.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

		JLabel title = new JLabel("Quest Recorder");
		title.setFont(title.getFont().deriveFont(Font.BOLD, 14f));
		title.setAlignmentX(LEFT_ALIGNMENT);
		body.add(title);
		body.add(Box.createVerticalStrut(4));
		JLabel subtitle = new JLabel("<html>Recording runs automatically on login/logout.<br/>Markers are optional: type a label and press F8.</html>");
		subtitle.setAlignmentX(LEFT_ALIGNMENT);
		body.add(subtitle);
		body.add(Box.createVerticalStrut(10));

		body.add(fieldLabel("Objective"));
		objectiveField.setMaximumSize(new Dimension(Short.MAX_VALUE, 28));
		objectiveField.setAlignmentX(LEFT_ALIGNMENT);
		body.add(objectiveField);
		body.add(Box.createVerticalStrut(8));

		body.add(fieldLabel("Marker label (optional)"));
		markerField.setMaximumSize(new Dimension(Short.MAX_VALUE, 28));
		markerField.setAlignmentX(LEFT_ALIGNMENT);
		body.add(markerField);
		body.add(Box.createVerticalStrut(6));

		JPanel buttons = new JPanel();
		buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
		buttons.setAlignmentX(LEFT_ALIGNMENT);
		startStopButton.addActionListener(e ->
		{
			if (recorder.isRecording())
			{
				stopRecording.accept("panel");
			}
			else
			{
				startRecording.accept(objectiveField.getText());
			}
		});
		markerButton.addActionListener(e -> addMarker.accept(markerField.getText()));
		buttons.add(startStopButton);
		buttons.add(Box.createHorizontalStrut(6));
		buttons.add(markerButton);
		body.add(buttons);
		body.add(Box.createVerticalStrut(10));

		body.add(fieldLabel("Status"));
		statusArea.setEditable(false);
		statusArea.setLineWrap(true);
		statusArea.setWrapStyleWord(true);
		statusArea.setAlignmentX(LEFT_ALIGNMENT);
		statusArea.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createEtchedBorder(),
			BorderFactory.createEmptyBorder(4, 4, 4, 4)));
		body.add(statusArea);
		body.add(Box.createVerticalGlue());

		add(body, BorderLayout.NORTH);

		statusTimer = new Timer(1000, e -> refreshStatus());
		statusTimer.start();
		refreshStatus();
	}

	private static JLabel fieldLabel(String text)
	{
		JLabel l = new JLabel(text, SwingConstants.LEFT);
		l.setAlignmentX(LEFT_ALIGNMENT);
		return l;
	}

	public String getObjectiveText()
	{
		return objectiveField.getText();
	}

	public void setObjectiveText(String text)
	{
		if (text != null)
		{
			objectiveField.setText(text);
		}
	}

	public String getMarkerText()
	{
		return markerField.getText();
	}

	/** Refreshes button label and status text. Call on the EDT. */
	public void refreshStatus()
	{
		boolean recording = recorder.isRecording();
		startStopButton.setText(recording ? "Stop recording" : "Start recording");
		markerButton.setEnabled(recording);
		StringBuilder sb = new StringBuilder();
		sb.append(recording ? "RECORDING" : "Not recording").append('\n');
		sb.append("Events: ").append(recorder.getEventCount()).append('\n');
		sb.append("Position: ").append(recorder.getPositionDisplay()).append('\n');
		String file = recorder.getCurrentFileName();
		if (file != null)
		{
			sb.append("File: ").append(file).append('\n');
		}
		sb.append("Traces: plugin-data/quest-recorder/sessions/");
		statusArea.setText(sb.toString());
	}
}

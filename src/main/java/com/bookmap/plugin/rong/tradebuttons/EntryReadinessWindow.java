package com.bookmap.plugin.rong.tradebuttons;

import com.bookmap.plugin.rong.miniviteapp.core.controllers.EntryReadiness;
import com.google.gson.*;
import java.awt.*;
import java.awt.event.*;
import java.util.Map;
import java.util.function.Supplier;
import javax.swing.*;

/** Automatic modeless load report; no broker requests and no trading controls. */
public final class EntryReadinessWindow implements AutoCloseable {
    private static final java.util.concurrent.atomic.AtomicBoolean unavailableWarningVisible = new java.util.concurrent.atomic.AtomicBoolean();
    public static void showUnavailable(String reason) {
        if (GraphicsEnvironment.isHeadless() || !unavailableWarningVisible.compareAndSet(false, true)) return;
        SwingUtilities.invokeLater(() -> {
            JOptionPane pane = new JOptionPane(reason, JOptionPane.WARNING_MESSAGE);
            JDialog dialog = pane.createDialog("Entries unavailable"); dialog.setModal(false);
            dialog.addWindowListener(new WindowAdapter() {
                @Override public void windowClosed(WindowEvent event) { unavailableWarningVisible.set(false); }
            });
            dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE); dialog.setVisible(true);
        });
    }
    private final Supplier<Map<String, JsonObject>> snapshots;
    private JFrame frame;
    private JEditorPane text;
    private JScrollPane scroll;
    private Timer timer;
    private String lastHtml = "";
    private boolean closed;

    public EntryReadinessWindow(Supplier<Map<String, JsonObject>> snapshots) { this.snapshots = snapshots; }

    public void open() {
        SwingUtilities.invokeLater(() -> {
            if (closed || GraphicsEnvironment.isHeadless()) return;
            if (frame == null) {
                frame = new JFrame("Entry check — LIVE");
                frame.getRootPane().putClientProperty("bmtrader.noChartHover", true);
                text = new JEditorPane("text/html", ""); text.setEditable(false);
                scroll = new JScrollPane(text); frame.add(scroll);
                frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
                frame.setSize(760, 700); frame.setLocationByPlatform(true);
                frame.addWindowListener(new WindowAdapter() {
                    @Override public void windowClosing(WindowEvent event) { timer.stop(); }
                });
                timer = new Timer(1000, event -> refresh());
            }
            refresh(); timer.start(); frame.setVisible(true); frame.toFront();
        });
    }

    private void refresh() {
        if (closed || frame == null) return;
        String html;
        try { html = reportHtml(snapshots.get()); }
        catch (RuntimeException error) { html = "<html><body>Entry check unavailable; see the native log. Entries have not been verified.</body></html>"; }
        if (html.equals(lastHtml)) return;
        lastHtml = html;
        int position = scroll.getVerticalScrollBar().getValue();
        text.setText(html); text.setCaretPosition(0);
        SwingUtilities.invokeLater(() -> { if (!closed && scroll != null) scroll.getVerticalScrollBar().setValue(position); });
    }

    static String reportHtml(Map<String, JsonObject> snapshots) {
        StringBuilder html = new StringBuilder("<html><body style='font-family:sans-serif;font-size:12px;padding:12px'>"
                + "<h2>Entry check</h2><p>Automatically checked on plugin load. Updates while this window is open.</p>"
                + "<p><b>Red:</b> known blocks for normal entry buttons. <b>Amber:</b> requirements or blocks for the named action. "
                + "Prices, stops, liquidity and account state can change; submission checks still apply.</p>");
        if (snapshots.isEmpty()) html.append("<p>Waiting for selected stocks / chart attachment. Entries have not been verified.</p>");
        for (Map.Entry<String, JsonObject> stock : snapshots.entrySet()) {
            html.append("<h3>").append(escape(stock.getKey())).append("</h3>");
            JsonObject readiness = stock.getValue();
            if (!readiness.has("common")) { html.append("<p style='color:#a00000'>Native runtime / account unavailable. Check connection status and native logs.</p>"); continue; }
            boolean blocked = false;
            for (String field : new String[]{"common", "long", "short", "checks"}) {
                if (!readiness.has(field) || readiness.getAsJsonArray(field).isEmpty()) continue;
                boolean conditional = field.equals("checks"); blocked |= !conditional;
                html.append("<p style='color:").append(conditional ? "#805000" : "#a00000").append("'><b>")
                        .append(field.equals("common") ? "Both sides" : field.equals("checks") ? "Action checks" : field.equals("long") ? "Long" : "Short")
                        .append("</b></p><ul>");
                for (JsonElement reason : readiness.getAsJsonArray(field)) html.append("<li>").append(escape(reason.getAsString())).append("</li>");
                html.append("</ul>");
            }
            if (!blocked) html.append("<p>No standing normal-entry block detected. Review the action checks above.</p>");
        }
        return html.append("<h3>Checks that depend on the action you submit</h3><p>").append(escape(EntryReadiness.remainingChecks()))
                .append("</p><p>Configured/implied market-cap and 900K/4x premarket-volume eligibility filters were removed in v1.59. "
                        + "The watchlist stock-count limit was removed in v1.60. Live minute-volume/dollar and Bookmap executed-liquidity rules remain.</p></body></html>").toString();
    }
    private static String escape(String value) { return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }
    @Override public void close() {
        SwingUtilities.invokeLater(() -> { closed = true; if (timer != null) timer.stop(); if (frame != null) frame.dispose(); });
    }
}

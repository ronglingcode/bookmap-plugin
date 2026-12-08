package com.bookmap.plugin.rong.tradebuttons;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.AWTEvent;
import java.awt.Toolkit;
import java.awt.event.AWTEventListener;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.JTextField;
import javax.swing.JTextArea;
import javax.swing.border.EmptyBorder;

import com.bookmap.plugin.rong.BookmapPriceNormalizer;
import com.bookmap.plugin.rong.CorePlanConfigDefinition;
import com.bookmap.plugin.rong.NativeConnectionStatus;
import com.bookmap.plugin.rong.PluginLog;
import com.bookmap.plugin.rong.SignalWebSocketServer;
import com.bookmap.plugin.rong.WallThresholdConfig;
import com.bookmap.plugin.rong.VerticalWindowLayout;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap.Mode;
import com.google.gson.JsonObject;

/**
 * Floating always-on-top trade button panel for a single symbol.
 */
public class TradeButtonWindow {

    private static final Color LONG_TRADEBOOK_BUTTON_COLOR = new Color(38, 139, 88);
    private static final Color SHORT_TRADEBOOK_BUTTON_COLOR = new Color(180, 62, 62);
    private static final Color WAITING_LONG_TRADEBOOK_BUTTON_COLOR = new Color(91, 119, 102);
    private static final Color WAITING_SHORT_TRADEBOOK_BUTTON_COLOR = new Color(139, 92, 92);
    private static final Color TRADEBOOK_BUTTON_TEXT_COLOR = Color.WHITE;
    private static final Color HOTKEY_BUTTON_HOVER_COLOR = new Color(222, 235, 255);
    private static final Color ENTRY_LOCKOUT_BUTTON_COLOR = new Color(170, 35, 35);
    private static final Color ENTRY_LOCKOUT_BUTTON_HOVER_COLOR = new Color(195, 45, 45);
    private static final Color MODE_BREAKOUT_BACKGROUND = new Color(38, 139, 88);
    private static final Color MODE_MARKET_BACKGROUND = new Color(190, 121, 28);
    private static final Color MODE_TEXT_COLOR = Color.WHITE;
    private static final Color THRESHOLD_BACKGROUND = new Color(232, 238, 246);
    private static final Color THRESHOLD_TEXT_COLOR = new Color(24, 35, 46);
    private static final int CONTENT_WIDTH = VerticalWindowLayout.CONTENT_WIDTH;
    private static final int ENTRY_COLUMNS = 2;
    private static final int WALL_THRESHOLD_REFRESH_MS = 200;
    private static final String SHIFT_DOWN_CLIENT_PROPERTY = "rong.shiftDownForClick";
    private static final Object SHIFT_LISTENER_LOCK = new Object();
    private static final Set<TradeButtonWindow> OPEN_WINDOWS =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> PRESSED_SHIFT_KEYS =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile AWTEventListener shiftStateListener;
    private static volatile boolean shiftPressed;

    private final String symbol;
    private final SignalWebSocketServer server;
    private final IntSupplier wallThresholdFloorSupplier;
    private final NativeConnectionStatus connectionStatus;
    private final Consumer<NativeConnectionStatus.Snapshot> connectionStatusListener;
    private final SignalWebSocketServer.TradeButtonConfigListener buttonConfigListener;
    private final SignalWebSocketServer.CorePlanConfigListener corePlanConfigListener;
    private final SignalWebSocketServer.EntryRetestStateListener entryRetestStateListener;
    private final Set<JButton> longEntryButtons =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<JButton> shortEntryButtons =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private JFrame frame;
    private JPanel buttonPanel;
    private PremarketTradingPanel premarketPanel;
    private volatile boolean premarketEnabled;
    private boolean premarketPanelShown;
    private List<TradebookButtonGroup> currentTradebooks = Collections.emptyList();
    public void setPremarketEnabled(boolean enabled) {
        premarketEnabled = enabled;
        SwingUtilities.invokeLater(() -> { if (!disposed && buttonPanel != null) renderButtons(currentTradebooks); });
    }
    private HotkeyRiskPanel hotkeyRiskPanel;
    private JLabel shiftModeLabel;
    private JLabel wallThresholdLabel;
    private JLabel entryReadinessLabel;
    private JLabel schwabStatusLabel;
    private JLabel massiveHistoryStatusLabel;
    private JLabel massiveStreamStatusLabel;
    private Timer wallThresholdTimer;
    private volatile CorePlanConfigDefinition corePlanConfig;
    private JDialog corePlanDialog;
    private JTextField coreTargetField;
    private JTextField coreCountField;
    private JLabel corePlanStatusLabel;
    private JButton corePlanUpdateButton;
    private String pendingCorePlanRequestId = "";
    private String lastReminderTradeId = "";
    private volatile SignalWebSocketServer.EntryRetestState entryRetestState;
    private volatile boolean disposed;
    private final TradeButtonRefresh buttonRefresh = new TradeButtonRefresh(
            () -> TradeButtonRefresh.pressed(buttonPanel), this::renderButtons);

    public TradeButtonWindow(String symbol, SignalWebSocketServer server,
                             IntSupplier wallThresholdFloorSupplier) {
        this(symbol, server, wallThresholdFloorSupplier, new NativeConnectionStatus());
    }

    public TradeButtonWindow(String symbol, SignalWebSocketServer server,
                             IntSupplier wallThresholdFloorSupplier,
                             NativeConnectionStatus connectionStatus) {
        this.symbol = symbol;
        this.server = server;
        this.wallThresholdFloorSupplier = wallThresholdFloorSupplier == null
                ? () -> WallThresholdConfig.DEFAULT_THRESHOLD_FLOOR
                : wallThresholdFloorSupplier;
        this.connectionStatus = connectionStatus;
        this.connectionStatusListener = this::setConnectionStatus;
        this.buttonConfigListener = this::setButtons;
        this.corePlanConfigListener = this::setCorePlanConfig;
        this.entryRetestState = server.getEntryRetestState(symbol);
        this.entryRetestStateListener = this::setEntryRetestState;
        SwingUtilities.invokeLater(this::buildWindow);
    }

    private void buildWindow() {
        if (disposed) {
            return;
        }
        frame = new JFrame("Trade: " + symbol + " [LIVE]");
        frame.getRootPane().putClientProperty("bmtrader.noChartHover", true);
        frame.setAlwaysOnTop(true);
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.setResizable(false);
        frame.addWindowFocusListener(new WindowAdapter() {
            @Override
            public void windowGainedFocus(WindowEvent e) {
                updateModeLabel(shiftPressed);
            }
        });

        buttonPanel = new VerticalWindowLayout.Content();
        buttonPanel.setBorder(new EmptyBorder(8, 8, 8, 8));
        javax.swing.JScrollPane contentScroll = new javax.swing.JScrollPane(buttonPanel);
        contentScroll.setBorder(BorderFactory.createEmptyBorder());
        contentScroll.setHorizontalScrollBarPolicy(javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        contentScroll.getVerticalScrollBar().setUnitIncrement(24);
        frame.setContentPane(contentScroll);
        registerShiftTracker(this);
        renderButtons(Collections.emptyList());
        startWallThresholdTimer();
        frame.setVisible(true);

        server.registerTradeButtonConfigListener(symbol, buttonConfigListener);
        server.registerCorePlanConfigListener(symbol, corePlanConfigListener);
        server.registerEntryRetestStateListener(symbol, entryRetestStateListener);
        connectionStatus.addListener(connectionStatusListener);
    }

    private void setButtons(List<TradebookButtonGroup> tradebooks) {
        SwingUtilities.invokeLater(() -> {
            if (!disposed) {
                buttonRefresh.request(tradebooks);
            }
        });
    }

    private void setEntryRetestState(SignalWebSocketServer.EntryRetestState state) {
        entryRetestState = state;
        SwingUtilities.invokeLater(() -> {
            if (!disposed) {
                refreshEntryButtonStyles();
            }
        });
    }

    private void setCorePlanConfig(CorePlanConfigDefinition config) {
        SwingUtilities.invokeLater(() -> {
            if (disposed) {
                return;
            }
            corePlanConfig = config;
            if (!pendingCorePlanRequestId.isEmpty()
                    && pendingCorePlanRequestId.equals(config.getRequestId())) {
                if ("success".equalsIgnoreCase(config.getUpdateStatus())) {
                    PluginLog.action(symbol, "Local exit plan updated (no broker request; persistence requested): target "
                            + formatPrice(config.getCoreTarget()) + ", count " + config.getCoreCount());
                    closeCorePlanDialog();
                } else if ("error".equalsIgnoreCase(config.getUpdateStatus())) {
                    pendingCorePlanRequestId = "";
                    if (corePlanUpdateButton != null) {
                        corePlanUpdateButton.setEnabled(true);
                    }
                    if (corePlanStatusLabel != null) {
                        corePlanStatusLabel.setForeground(SHORT_TRADEBOOK_BUTTON_COLOR);
                        corePlanStatusLabel.setText(config.getError().isEmpty()
                                ? "Native runtime rejected the update."
                                : config.getError());
                    }
                }
            }

            if (config.hasActiveTrade() && config.isReminderRequested()) {
                String reminderId = config.getTradeId().isEmpty()
                        ? symbol + ":" + config.getTimestamp()
                        : config.getTradeId();
                if (!reminderId.equals(lastReminderTradeId)) {
                    lastReminderTradeId = reminderId;
                    showCorePlanDialog(true);
                }
            }
        });
    }

    private void showCorePlanDialog(boolean reminder) {
        if (disposed) {
            return;
        }
        CorePlanConfigDefinition config = corePlanConfig;
        if (config == null || !config.hasActiveTrade()) {
            JOptionPane.showMessageDialog(
                    frame,
                    "No active trade plan is available for " + symbol + ".",
                    "Update Exit Plan",
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (corePlanDialog != null && corePlanDialog.isDisplayable()) {
            corePlanDialog.toFront();
            corePlanDialog.requestFocus();
            return;
        }

        corePlanDialog = new JDialog(
                frame,
                (reminder ? "Review" : "Update") + " Exit Plan - " + symbol,
                false);
        corePlanDialog.setAlwaysOnTop(true);
        corePlanDialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        corePlanDialog.setResizable(false);
        corePlanDialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent e) {
                clearCorePlanDialogReferences();
            }
        });

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(new EmptyBorder(12, 12, 12, 12));
        JLabel info = new JLabel(buildCorePlanInfo(config));
        root.add(info, BorderLayout.NORTH);

        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));

        JPanel fields = new JPanel(new GridLayout(2, 2, 8, 8));
        fields.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Editable"),
                BorderFactory.createEmptyBorder(4, 6, 6, 6)));
        fields.add(new JLabel("Core target"));
        coreTargetField = new JTextField(formatPrice(config.getCoreTarget()), 10);
        fields.add(coreTargetField);
        fields.add(new JLabel("Core count"));
        coreCountField = new JTextField(Integer.toString(config.getCoreCount()), 10);
        fields.add(coreCountField);
        content.add(fields);
        content.add(createPlanReminderPanel(config));
        root.add(content, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout(8, 8));
        corePlanStatusLabel = new JLabel(reminder
                ? "Third partial taken — review or keep this plan."
                : "The final restricted partials must exit at the buffer or better.");
        footer.add(corePlanStatusLabel, BorderLayout.NORTH);
        JPanel actions = new JPanel(new GridLayout(1, 2, 8, 0));
        JButton keepButton = new JButton("Keep Current");
        keepButton.addActionListener(e -> closeCorePlanDialog());
        corePlanUpdateButton = new JButton("Update");
        corePlanUpdateButton.addActionListener(e -> submitCorePlanUpdate());
        actions.add(keepButton);
        actions.add(corePlanUpdateButton);
        footer.add(actions, BorderLayout.SOUTH);
        root.add(footer, BorderLayout.SOUTH);

        corePlanDialog.setContentPane(root);
        corePlanDialog.pack();
        corePlanDialog.setLocationRelativeTo(frame);
        corePlanDialog.setVisible(true);
        coreTargetField.requestFocusInWindow();
        coreTargetField.selectAll();
    }

    private String buildCorePlanInfo(CorePlanConfigDefinition config) {
        return "<html><b>" + (config.isLongPosition() ? "Long" : "Short") + " " + symbol + "</b>"
                + " &nbsp; Entry: " + formatPrice(config.getEntryPrice())
                + " &nbsp; 90% buffer: " + formatPrice(config.getBufferedTarget())
                + "<br>Partials taken: " + config.getPartialsTaken() + "/10"
                + " &nbsp; (first 3 are always unrestricted)</html>";
    }

    private JPanel createPlanReminderPanel(CorePlanConfigDefinition config) {
        JPanel reminder = new JPanel();
        reminder.setLayout(new BoxLayout(reminder, BoxLayout.Y_AXIS));
        reminder.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Plan reminder"),
                BorderFactory.createEmptyBorder(4, 6, 6, 6)));

        JLabel runnerCount = new JLabel("Runner count: " + config.getRunnerCount());
        runnerCount.setAlignmentX(Component.LEFT_ALIGNMENT);
        reminder.add(runnerCount);

        JLabel runnerConditionLabel = new JLabel("Runner condition");
        runnerConditionLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        reminder.add(runnerConditionLabel);
        reminder.add(createReadOnlyPlanText(config.getRunnerCondition(), 2));

        JLabel corePlanLabel = new JLabel("Core plan");
        corePlanLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        reminder.add(corePlanLabel);
        reminder.add(createReadOnlyPlanText(config.getCorePlan(), 5));
        return reminder;
    }

    private JTextArea createReadOnlyPlanText(String value, int preferredRows) {
        String displayValue = value == null || value.trim().isEmpty() ? "—" : value.trim();
        int lineCount = displayValue.split("\\R", -1).length;
        JTextArea text = new JTextArea(
                displayValue,
                Math.max(1, Math.min(6, Math.max(preferredRows, lineCount))),
                42);
        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setBackground(THRESHOLD_BACKGROUND);
        text.setBorder(BorderFactory.createEmptyBorder(4, 6, 4, 6));
        text.setAlignmentX(Component.LEFT_ALIGNMENT);
        return text;
    }

    private void submitCorePlanUpdate() {
        CorePlanConfigDefinition config = corePlanConfig;
        if (config == null || !config.hasActiveTrade()
                || coreTargetField == null || coreCountField == null) {
            return;
        }

        double target;
        int count;
        try {
            target = Double.parseDouble(coreTargetField.getText().trim());
            count = Integer.parseInt(coreCountField.getText().trim());
        } catch (NumberFormatException e) {
            showCorePlanValidationError("Target must be a number and count must be a whole number.");
            return;
        }
        if (!Double.isFinite(target) || target <= 0) {
            showCorePlanValidationError("Core target must be a positive number.");
            return;
        }
        if (count < 0 || count > 7) {
            showCorePlanValidationError("Core count must be an integer from 0 to 7.");
            return;
        }
        if ((config.isLongPosition() && target <= config.getEntryPrice())
                || (!config.isLongPosition() && target >= config.getEntryPrice())) {
            showCorePlanValidationError("Core target must be "
                    + (config.isLongPosition() ? "above" : "below")
                    + " entry " + formatPrice(config.getEntryPrice()) + ".");
            return;
        }

        pendingCorePlanRequestId = symbol + ":" + System.nanoTime();
        corePlanUpdateButton.setEnabled(false);
        corePlanStatusLabel.setForeground(THRESHOLD_TEXT_COLOR);
        corePlanStatusLabel.setText("Saving locally...");

        JsonObject json = new JsonObject();
        json.addProperty("type", "core_plan_update");
        BookmapPriceNormalizer.addWirePriceUnit(json);
        json.addProperty("symbol", symbol);
        json.addProperty("coreTarget", target);
        json.addProperty("coreCount", count);
        json.addProperty("requestId", pendingCorePlanRequestId);
        json.addProperty("timestamp", System.currentTimeMillis());
        server.dispatchTradingAction(json);
        PluginLog.detail(symbol, "Requested exit plan update: target "
                + formatPrice(target) + ", count " + count);
    }

    private void showCorePlanValidationError(String message) {
        if (corePlanStatusLabel != null) {
            corePlanStatusLabel.setForeground(SHORT_TRADEBOOK_BUTTON_COLOR);
            corePlanStatusLabel.setText(message);
        }
    }

    private void closeCorePlanDialog() {
        if (corePlanDialog != null) {
            corePlanDialog.dispose();
        }
        clearCorePlanDialogReferences();
    }

    private void clearCorePlanDialogReferences() {
        corePlanDialog = null;
        coreTargetField = null;
        coreCountField = null;
        corePlanStatusLabel = null;
        corePlanUpdateButton = null;
        pendingCorePlanRequestId = "";
    }

    private void renderButtons(List<TradebookButtonGroup> tradebooks) {
        if (disposed || buttonPanel == null) {
            return;
        }
        currentTradebooks = tradebooks == null ? Collections.emptyList() : tradebooks;
        longEntryButtons.clear();
        shortEntryButtons.clear();
        if (hotkeyRiskPanel != null) hotkeyRiskPanel.dispose();
        buttonPanel.removeAll();
        buttonPanel.setPreferredSize(null);
        buttonPanel.setLayout(new BoxLayout(buttonPanel, BoxLayout.Y_AXIS));
        addFullWidth(createModePanel());
        premarketPanelShown = premarketEnabled && !com.bookmap.plugin.rong.miniviteapp.core.marketdata.MarketClock.isRegularOrderTime(System.currentTimeMillis());
        if (premarketPanelShown) {
            if (premarketPanel == null) premarketPanel = new PremarketTradingPanel(symbol, server);
            addFullWidth(premarketPanel);
        } else if (premarketPanel != null) { premarketPanel.close(); premarketPanel = null; }
        if (!currentTradebooks.isEmpty()) {
            addFullWidth(createHotkeyPanel());
            hotkeyRiskPanel = new HotkeyRiskPanel(server.getHotkeyRiskSelection(), symbol);
            addFullWidth(hotkeyRiskPanel);
        }

        boolean hasTradebookButtons = false;
        JPanel tradebookGrid = new JPanel(new GridLayout(0, 1, 6, 6));
        if (tradebooks != null && !tradebooks.isEmpty()) {
            for (TradebookButtonGroup tradebook : tradebooks) {
                if (!tradebook.getEntryMethods().isEmpty()) {
                    tradebookGrid.add(createTradebookPanel(tradebook));
                    hasTradebookButtons = true;
                }
            }
        }
        if (hasTradebookButtons) {
            addFullWidth(tradebookGrid);
        }
        if (!hasTradebookButtons) {
            JLabel waitingLabel = new JLabel(VerticalWindowLayout.wrapText("Normal entry unavailable: no valid trading plan", CONTENT_WIDTH), SwingConstants.CENTER);
            waitingLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
            buttonPanel.add(waitingLabel);
        }
        buttonPanel.revalidate();
        buttonPanel.repaint();
        if (frame != null) {
            VerticalWindowLayout.sizeToScreen(frame);
        }
    }

    private void addFullWidth(JPanel panel) {
        JPanel row = new JPanel(new BorderLayout()) {
            @Override public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
            }
        };
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.add(panel, BorderLayout.CENTER);
        buttonPanel.add(row);
    }

    private JPanel createHotkeyPanel() {
        GridBagLayout layout = new GridBagLayout();
        JPanel hotkeyPanel = new JPanel(layout);
        hotkeyPanel.setBorder(BorderFactory.createEmptyBorder(0, 0, 8, 0));
        hotkeyPanel.add(createHotkeyButton("Cancel Entry", "cancel", "KeyC"));
        hotkeyPanel.add(createHotkeyButton("Flatten", "flatten", "KeyF"));
        JButton flattenEligible = createHotkeyButton("Flatten Eligible", "flatten_eligible", "FlattenEligible");
        flattenEligible.setToolTipText("Close all partials allowed by the exit rules; keep protected core partials without locking future entries");
        hotkeyPanel.add(flattenEligible);
        hotkeyPanel.add(new JLabel());
        hotkeyPanel.add(createHotkeyButton("Add Partial 1", "add_partial", "KeyA", true));
        hotkeyPanel.add(createHotkeyButton("Add Partial 2", "add_2_partials", "KeyA", true));
        hotkeyPanel.add(createHotkeyButton("Market Out 1", "market_out_1_partial", "KeyM"));
        hotkeyPanel.add(createHotkeyButton("Market Out 2", "market_out_2_partials", "KeyM"));
        hotkeyPanel.add(createWallOutButton(1));
        hotkeyPanel.add(createWallOutButton(2));
        hotkeyPanel.add(createHotkeyButton("Market Out Half", "market_out_half", "KeyG", true));
        hotkeyPanel.add(createHotkeyButton("Swap", "swap", "KeyW"));
        JButton inputs = new JButton("Entry Inputs"); applyHotkeyButtonStyle(inputs); inputs.addActionListener(e -> showManualInputs()); hotkeyPanel.add(inputs);
        hotkeyPanel.add(createHotkeyButton("Target Override", "target_override", "KeyU"));
        JButton overrideReason = new JButton("Override Reason");
        applyHotkeyButtonStyle(overrideReason);
        overrideReason.addActionListener(e -> {
            Object side = JOptionPane.showInputDialog(frame, "Direction you overrode", "Target Override", JOptionPane.PLAIN_MESSAGE, null, new String[]{"Long", "Short"}, "Long");
            if (side == null) return;
            String reason = JOptionPane.showInputDialog(frame, "What changed in the trade?");
            if (reason == null || reason.isBlank()) return;
            JsonObject message = new JsonObject(); message.addProperty("type", "target_override_reason");
            message.addProperty("symbol", symbol); message.addProperty("isLong", side.equals("Long")); message.addProperty("reason", reason);
            server.dispatchTradingAction(message);
        });
        hotkeyPanel.add(overrideReason);
        JButton refreshAccount = new JButton("Refresh Acct");
        applyHotkeyButtonStyle(refreshAccount);
        refreshAccount.setToolTipText("Refresh broker positions, orders and fills for the account");
        refreshAccount.addActionListener(e -> {
            JsonObject action = new JsonObject(); action.addProperty("type", "account_refresh");
            action.addProperty("symbol", symbol);
            server.dispatchTradingAction(action);
        });
        hotkeyPanel.add(refreshAccount);
        hotkeyPanel.add(new JLabel());
        // Size each row independently so the two-line label only enlarges its own row.
        for (int index = 0; index < hotkeyPanel.getComponentCount(); index++) {
            GridBagConstraints cell = new GridBagConstraints();
            cell.gridx = index % 2;
            cell.gridy = index / 2;
            cell.weightx = 1;
            cell.fill = GridBagConstraints.BOTH;
            cell.insets = new Insets(index < 2 ? 0 : 6, index % 2 == 0 ? 0 : 6, 0, 0);
            layout.setConstraints(hotkeyPanel.getComponent(index), cell);
        }
        return hotkeyPanel;
    }

    private void showManualInputs() {
        String[] fields = {"customEntryPrice", "fixedQuantity"};
        String[] labels = {"Custom entry price (0 = automatic)", "Fixed shares (0 = risk sizing)"};
        JsonObject current = server.getManualInputs(symbol); JTextField[] inputs = new JTextField[fields.length]; JPanel panel = new JPanel(new GridLayout(0, 2, 8, 8));
        for (int i = 0; i < fields.length; i++) { panel.add(new JLabel(labels[i])); inputs[i] = new JTextField(current.has(fields[i]) ? current.get(fields[i]).getAsString() : "0", 12); panel.add(inputs[i]); }
        if (JOptionPane.showConfirmDialog(frame, panel, symbol + " Native Entry Inputs", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
        JsonObject action = new JsonObject(); action.addProperty("type", "manual_inputs"); action.addProperty("symbol", symbol);
        try { for (int i = 0; i < fields.length; i++) { double value = Double.parseDouble(inputs[i].getText().trim()); if (!Double.isFinite(value) || value < 0 || fields[i].equals("fixedQuantity") && value != Math.floor(value)) throw new IllegalArgumentException(); action.addProperty(fields[i], value); } }
        catch (IllegalArgumentException error) { JOptionPane.showMessageDialog(frame, "Use nonnegative prices and whole share quantities."); return; }
        server.dispatchTradingAction(action);
    }

    private JButton createHotkeyButton(String label, String id, String keyCode) {
        return createHotkeyButton(label, id, keyCode, false);
    }

    private JButton createWallOutButton(int count) {
        JButton button = createHotkeyButton("Wall Out " + count, "wall_out_" + count, "");
        button.setToolTipText("Move the next " + count + " exit pair(s) two cents ahead of the nearest wall with at least 5,000 lots");
        return button;
    }

    private JButton createHotkeyButton(String label, String id, String keyCode, boolean shiftKey) {
        JButton button = new JButton("Market Out Half".equals(label)
                ? "<html><center>Market Out<br>Half</center></html>" : label);
        button.getAccessibleContext().setAccessibleName(label);
        boolean locksFutureEntries = keyCode.equals("KeyF") || keyCode.equals("KeyU");
        applyHotkeyButtonStyle(button, locksFutureEntries);
        if (locksFutureEntries) {
            String warning = keyCode.equals("KeyF")
                    ? "Flattening a trade with active target commitments blocks new entries for this symbol and direction for the rest of the Eastern trading day"
                    : "Release target protection and block new entries for this symbol and direction for the rest of the Eastern trading day";
            button.setToolTipText(warning);
            button.getAccessibleContext().setAccessibleDescription(warning);
        }
        button.addActionListener(e -> sendHotkeyButtonMessage(id, label, keyCode, shiftKey));
        ButtonGestureTrace.attach(button, label, this::recordButtonGesture);
        return button;
    }

    private JPanel createModePanel() {
        JPanel modePanel = new JPanel(new BorderLayout(0, 4));
        modePanel.setBorder(BorderFactory.createEmptyBorder(0, 0, 8, 0));
        shiftModeLabel = new JLabel("", SwingConstants.CENTER);
        shiftModeLabel.setOpaque(true);
        shiftModeLabel.setForeground(MODE_TEXT_COLOR);
        shiftModeLabel.setFont(shiftModeLabel.getFont().deriveFont(Font.BOLD, 11f));
        shiftModeLabel.setBorder(BorderFactory.createEmptyBorder(2, 4, 2, 4));
        updateModeLabel(shiftPressed);

        wallThresholdLabel = new JLabel("", SwingConstants.CENTER);
        wallThresholdLabel.setOpaque(true);
        wallThresholdLabel.setForeground(THRESHOLD_TEXT_COLOR);
        wallThresholdLabel.setBackground(THRESHOLD_BACKGROUND);
        wallThresholdLabel.setFont(wallThresholdLabel.getFont().deriveFont(Font.BOLD, 12f));
        wallThresholdLabel.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        updateWallThresholdLabel();

        JPanel connectionPanel = new JPanel(new GridLayout(2, 2, 4, 4));
        schwabStatusLabel = createConnectionLabel();
        massiveHistoryStatusLabel = createConnectionLabel();
        massiveStreamStatusLabel = createConnectionLabel();
        connectionPanel.add(schwabStatusLabel);
        connectionPanel.add(massiveHistoryStatusLabel);
        connectionPanel.add(massiveStreamStatusLabel);
        connectionPanel.add(shiftModeLabel);
        setConnectionStatus(connectionStatus.snapshot());

        modePanel.add(connectionPanel, BorderLayout.NORTH);
        modePanel.add(wallThresholdLabel, BorderLayout.CENTER);
        entryReadinessLabel = new JLabel();
        entryReadinessLabel.setOpaque(true);
        entryReadinessLabel.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        entryReadinessLabel.setFont(entryReadinessLabel.getFont().deriveFont(Font.BOLD, 12f));
        JPanel readinessPanel = new JPanel(new BorderLayout(0, 4));
        readinessPanel.add(entryReadinessLabel, BorderLayout.CENTER);
        JButton entryCheck = new JButton("Entry Check"); applyHotkeyButtonStyle(entryCheck);
        entryCheck.addActionListener(event -> server.openEntryCheck());
        readinessPanel.add(entryCheck, BorderLayout.SOUTH);
        modePanel.add(readinessPanel, BorderLayout.SOUTH);
        updateEntryReadinessLabel();
        attachShiftMouseRefresh(modePanel);
        attachShiftMouseRefresh(shiftModeLabel);
        attachShiftMouseRefresh(wallThresholdLabel);
        return modePanel;
    }

    static String marketDataStatusText(JsonObject cap) {
        String state = cap.has("marketDataState") ? cap.get("marketDataState").getAsString() : "";
        if (state.equals("failed")) return "<b>Market data ERROR: processing failed</b><br>Fill counters incomplete; addon reload needed.";
        if (state.equals("stopped")) return "<b>Market data STOPPED</b><br>Fill counters unavailable.";
        if (state.equals("backpressure") || state.equals("catching_up")
                || cap.has("processingDelayed") && cap.get("processingDelayed").getAsBoolean()) {
            String depth = cap.has("queueDepth") ? String.format(Locale.US, "%,d", cap.get("queueDepth").getAsLong()) : "?";
            String lag = cap.has("lagMillis") ? String.format(Locale.US, "%,d", cap.get("lagMillis").getAsLong()) : "?";
            return "<b>Market data CATCHING UP</b><br>Queued: " + depth + " | Lag: " + lag + " ms"
                    + "<br>" + (state.equals("backpressure") ? "Intake slowed; preserving all events." : "Counters delayed; recovering automatically.");
        }
        if (cap.has("historyLoading") && cap.get("historyLoading").getAsBoolean())
            return "History loading; fill counts incomplete.";
        return "";
    }

    static String entryReadinessText(JsonObject readiness) {
        if (!readiness.has("common")) return "Normal entry status unavailable; native runtime not ready.";
        List<String> lines = new ArrayList<>();
        for (String field : new String[]{"common", "long", "short"}) {
            if (!readiness.has(field)) continue;
            for (var reason : readiness.getAsJsonArray(field)) {
                String text = reason.getAsString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
                lines.add((field.equals("common") ? "Both sides" : field.equals("long") ? "Long" : "Short") + ": " + text);
            }
        }
        int actionChecks = readiness.has("checks") ? readiness.getAsJsonArray("checks").size() : 0;
        String note = "<br>Action checks: " + actionChecks + ". See Entry Check.<br>Chart B/S keys stop at 10:00 ET.";
        return lines.isEmpty() ? "No standing normal-entry block detected.<br>Stop, entry price, size and broker checks still apply." + note
                : "<b>NORMAL ENTRY BLOCKERS</b><br>" + String.join("<br>", lines)
                + "<br>Add / swap rules differ; Bookmap fills and retests are shown separately." + note;
    }

    private void updateEntryReadinessLabel() {
        if (entryReadinessLabel == null) return;
        JsonObject readiness = server.getEntryReadiness(symbol);
        boolean blocked = !readiness.has("common");
        for (String field : new String[]{"common", "long", "short"})
            blocked |= readiness.has(field) && !readiness.getAsJsonArray(field).isEmpty();
        String text = VerticalWindowLayout.wrapHtml(entryReadinessText(readiness), CONTENT_WIDTH - 32);
        if (!text.equals(entryReadinessLabel.getText())) {
            entryReadinessLabel.setText(text);
            entryReadinessLabel.setBackground(blocked ? new Color(255, 220, 220) : THRESHOLD_BACKGROUND);
            entryReadinessLabel.setForeground(blocked ? new Color(150, 20, 20) : THRESHOLD_TEXT_COLOR);
            if (frame != null) VerticalWindowLayout.sizeToScreen(frame);
        }
    }

    static String liquidityStatusText(JsonObject cap) {
        String processing = marketDataStatusText(cap);
        String prefix = processing.isEmpty() ? "" : processing + "<br>";
        if (BookmapSizeCap.mode(cap) == Mode.NORMAL_1R)
            return prefix + "NORMAL 1R: risk capped at 1.00R<br>No qualifying wall fills required.";
        if (!BookmapSizeCap.liquidityRequired(cap))
            return prefix + "Liquidity requirement OFF<br>Disabled from 09:35 New York time.";
        String state = cap.has("marketDataState") ? cap.get("marketDataState").getAsString() : "";
        if (state.equals("failed") || state.equals("stopped"))
            return prefix + "<b>ENTRY BLOCKED: liquidity evidence unavailable</b>";
        long largest = cap.get("largestOrderSize").getAsLong();
        int required = cap.get("requiredOrderSize").getAsInt();
        long rolling = (long) BookmapSizeCap.rollingSize(cap);
        boolean loading = cap.has("historyLoading") && cap.get("historyLoading").getAsBoolean();
        boolean delayed = cap.has("processingDelayed") && cap.get("processingDelayed").getAsBoolean();
        boolean incomplete = loading || delayed;
        String rules = "Single wall: " + formatShareSize(largest) + " | "
                + (incomplete ? "INCOMPLETE" : largest >= required ? "MET" : "WAITING")
                + "<br>Best 2s: " + formatShareSize(rolling) + " | "
                + (incomplete ? "INCOMPLETE" : rolling >= required ? "MET" : "WAITING")
                + "<br>Required: " + formatShareSize(required) + " | 2s contributor: &ge;"
                + formatShareSize(BookmapSizeCap.rollingContributorMinimum(required));
        if (BookmapSizeCap.mode(cap) == Mode.STRICT) {
            if (incomplete) return prefix + rules + "<br><b>STRICT: ENTRY BLOCKED until data catches up</b>";
            boolean qualified = BookmapSizeCap.liquidityQualified(cap);
            return prefix + rules
                    + "<br><b>STRICT: " + (qualified ? "liquidity threshold met" : "ENTRY BLOCKED until qualifying fills")
                    + "</b><br>Either rule qualifies; requirement ends at 09:35 New York time.";
        }
        return prefix + rules + "<br>Cap: "
                + String.format(Locale.US, "%.2fR", cap.get("maxRiskMultiple").getAsDouble())
                + "<br>PROPORTIONAL: size capped by qualifying liquidity"
                + "<br>Uses the larger result from either rule.";
    }

    private void setConnectionStatus(NativeConnectionStatus.Snapshot status) {
        SwingUtilities.invokeLater(() -> {
            if (disposed || schwabStatusLabel == null) return;
            updateConnectionLabel(schwabStatusLabel, "Schwab", status.getSchwab(), status.isSchwabConnected());
            updateConnectionLabel(massiveHistoryStatusLabel, "History", status.getMassiveHistory(), status.isMassiveHistoryReady());
            updateConnectionLabel(massiveStreamStatusLabel, "Stream", status.getMassiveStream(), status.isMassiveStreamReceiving());
        });
    }

    private JLabel createConnectionLabel() {
        JLabel label = new JLabel("", SwingConstants.CENTER);
        label.setOpaque(true); label.setForeground(Color.WHITE);
        label.setFont(label.getFont().deriveFont(Font.BOLD, 11f));
        label.setBorder(BorderFactory.createEmptyBorder(2, 4, 2, 4));
        return label;
    }

    private void updateConnectionLabel(JLabel label, String name, String value, boolean healthy) {
        label.setText(name);
        label.setToolTipText(name + ": " + value);
        label.getAccessibleContext().setAccessibleDescription(name + ": " + value);
        label.setBackground(healthy ? MODE_BREAKOUT_BACKGROUND : SHORT_TRADEBOOK_BUTTON_COLOR);
    }

    private JPanel createTradebookPanel(TradebookButtonGroup tradebook) {
        JPanel tradebookPanel = new JPanel(new BorderLayout(0, 6));
        tradebookPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createEmptyBorder(0, 0, 8, 0),
                BorderFactory.createCompoundBorder(
                        BorderFactory.createEtchedBorder(),
                        BorderFactory.createEmptyBorder(6, 6, 6, 6))));

        JPanel entryMethodPanel = createEntryMethodPanel(tradebook);
        tradebookPanel.add(entryMethodPanel, BorderLayout.CENTER);
        return tradebookPanel;
    }

    private JPanel createEntryMethodPanel(TradebookButtonGroup tradebook) {
        List<JButton> risks = new ArrayList<>();
        List<JButton> shares = new ArrayList<>();
        for (String method : tradebook.getEntryMethods()) {
            (method.endsWith(" sh") ? shares : risks).add(createEntryButton(tradebook, method));
        }
        JPanel panel = new JPanel(new GridLayout(0, 1, 0, 6));
        appendEntryRows(panel, risks, ENTRY_COLUMNS);
        appendEntryRows(panel, shares, 2);
        return panel;
    }

    static void appendEntryRows(JPanel panel, List<JButton> buttons, int columns) {
        for (int start = 0; start < buttons.size(); start += columns) {
            JPanel row = new JPanel(new GridLayout(1, columns, 6, 0));
            for (int index = start; index < Math.min(start + columns, buttons.size()); index++) row.add(buttons.get(index));
            while (row.getComponentCount() < columns) row.add(new JLabel());
            panel.add(row);
        }
    }

    private JButton createEntryButton(TradebookButtonGroup tradebook, String entryMethod) {
        JButton button = new JButton(entryMethod);
        applyTradebookButtonStyle(button, tradebook.isLong());
        (tradebook.isLong() ? longEntryButtons : shortEntryButtons).add(button);
        button.putClientProperty(SHIFT_DOWN_CLIENT_PROPERTY, Boolean.FALSE);
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                if (button.getModel().isPressed()) {
                    boolean shiftDown = isShiftModified(e);
                    button.putClientProperty(SHIFT_DOWN_CLIENT_PROPERTY, shiftDown);
                    setShiftPressed(shiftDown);
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                boolean shiftDown = isShiftModified(e);
                button.putClientProperty(SHIFT_DOWN_CLIENT_PROPERTY, shiftDown);
                setShiftPressed(shiftDown);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                setShiftPressed(isShiftModified(e));
            }

            @Override
            public void mouseExited(MouseEvent e) {
                button.putClientProperty(SHIFT_DOWN_CLIENT_PROPERTY, Boolean.FALSE);
                setShiftPressed(isShiftModified(e));
            }
        });
        button.addActionListener(e -> {
            boolean useMarketOrder = isMarketOrderAction(e, button);
            button.putClientProperty(SHIFT_DOWN_CLIENT_PROPERTY, Boolean.FALSE);
            setShiftPressed(useMarketOrder);
            sendTradeButtonMessage(tradebook, entryMethod, useMarketOrder);
        });
        ButtonGestureTrace.attach(button, tradebook.getLabel() + " " + entryMethod,
                this::recordButtonGesture);
        return button;
    }

    private void applyTradebookButtonStyle(JButton button, boolean sideIsLong) {
        button.setMargin(new Insets(6, 4, 6, 4));
        Color color = getTradebookButtonColor(sideIsLong);
        button.setBackground(color);
        button.setForeground(TRADEBOOK_BUTTON_TEXT_COLOR);
        button.setOpaque(true);
        button.setBorderPainted(false);
        button.setContentAreaFilled(true);
        button.setRolloverEnabled(true);
        attachShiftMouseRefresh(button);
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                if (button.isEnabled()) {
                    button.setBackground(brighten(getTradebookButtonColor(sideIsLong)));
                }
            }

            @Override
            public void mouseExited(MouseEvent e) {
                button.setBackground(getTradebookButtonColor(sideIsLong));
            }
        });
    }

    private void refreshEntryButtonStyles() {
        Color longColor = getTradebookButtonColor(true);
        for (JButton button : longEntryButtons) {
            button.setBackground(longColor);
        }
        Color shortColor = getTradebookButtonColor(false);
        for (JButton button : shortEntryButtons) {
            button.setBackground(shortColor);
        }
    }

    private void applyHotkeyButtonStyle(JButton button) {
        applyHotkeyButtonStyle(button, false);
    }

    private void applyHotkeyButtonStyle(JButton button, boolean locksFutureEntries) {
        button.setMargin(new Insets(2, 4, 2, 4));
        if (locksFutureEntries) {
            button.setForeground(Color.WHITE);
            button.setFont(button.getFont().deriveFont(Font.BOLD));
            button.setBorderPainted(false);
            applyButtonHoverStyle(button, ENTRY_LOCKOUT_BUTTON_COLOR, ENTRY_LOCKOUT_BUTTON_HOVER_COLOR);
        } else {
            applyButtonHoverStyle(button, button.getBackground(), HOTKEY_BUTTON_HOVER_COLOR);
        }
    }

    private void applyButtonHoverStyle(JButton button, Color baseColor, Color hoverColor) {
        button.setBackground(baseColor);
        button.setOpaque(true);
        button.setContentAreaFilled(true);
        button.setRolloverEnabled(true);
        attachShiftMouseRefresh(button);
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                if (button.isEnabled()) {
                    button.setBackground(hoverColor);
                }
            }

            @Override
            public void mouseExited(MouseEvent e) {
                button.setBackground(baseColor);
            }
        });
    }

    private void attachShiftMouseRefresh(Component component) {
        component.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                setShiftPressed(isShiftModified(e));
            }

            @Override
            public void mousePressed(MouseEvent e) {
                setShiftPressed(isShiftModified(e));
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                setShiftPressed(isShiftModified(e));
            }
        });
    }

    private Color brighten(Color color) {
        return new Color(
                brightenChannel(color.getRed()),
                brightenChannel(color.getGreen()),
                brightenChannel(color.getBlue()));
    }

    private int brightenChannel(int value) {
        return Math.min(255, value + 38);
    }

    private Color getTradebookButtonColor(boolean sideIsLong) {
        boolean waiting = entryRetestState != null
                && entryRetestState.isEntryRetestPending(sideIsLong);
        if (sideIsLong) {
            return waiting
                    ? WAITING_LONG_TRADEBOOK_BUTTON_COLOR
                    : LONG_TRADEBOOK_BUTTON_COLOR;
        }
        return waiting
                ? WAITING_SHORT_TRADEBOOK_BUTTON_COLOR
                : SHORT_TRADEBOOK_BUTTON_COLOR;
    }

    static boolean isShiftModified(ActionEvent event) {
        if (event == null) {
            return false;
        }
        int modifiers = event.getModifiers();
        return (modifiers & ActionEvent.SHIFT_MASK) != 0
                || (modifiers & InputEvent.SHIFT_DOWN_MASK) != 0;
    }

    private static boolean isShiftModified(MouseEvent event) {
        return event != null && event.isShiftDown();
    }

    private static boolean isMarketOrderAction(ActionEvent event, JButton button) {
        return isMarketOrderAction(event, button, shiftPressed);
    }

    static boolean isMarketOrderAction(ActionEvent event, JButton button, boolean trackedShiftPressed) {
        return isShiftModified(event)
                || Boolean.TRUE.equals(button.getClientProperty(SHIFT_DOWN_CLIENT_PROPERTY))
                || trackedShiftPressed;
    }

    private void updateModeLabel(boolean marketMode) {
        if (shiftModeLabel == null) {
            return;
        }
        shiftModeLabel.setText("[" + symbol + "] " + (marketMode ? "MKT" : "Break"));
        String description = marketMode
                ? "[" + symbol + "] Mode: MARKET - Shift pressed"
                : "[" + symbol + "] Mode: BREAKOUT - Shift not pressed";
        shiftModeLabel.setToolTipText(description);
        shiftModeLabel.getAccessibleContext().setAccessibleDescription(description);
        shiftModeLabel.setBackground(marketMode ? MODE_MARKET_BACKGROUND : MODE_BREAKOUT_BACKGROUND);
    }

    private void startWallThresholdTimer() {
        if (wallThresholdTimer != null) {
            return;
        }
        wallThresholdTimer = new Timer(WALL_THRESHOLD_REFRESH_MS, e -> {
            boolean showPremarket = premarketEnabled && !com.bookmap.plugin.rong.miniviteapp.core.marketdata.MarketClock.isRegularOrderTime(System.currentTimeMillis());
            if (showPremarket != premarketPanelShown) buttonRefresh.request(currentTradebooks);
            updateWallThresholdLabel();
        });
        wallThresholdTimer.setRepeats(true);
        wallThresholdTimer.start();
        updateWallThresholdLabel();
    }

    private void updateWallThresholdLabel() {
        // Wrapping status text changes row heights. Keep the pressed control still
        // until its normal mouse-up action has completed.
        if (wallThresholdLabel == null || TradeButtonRefresh.pressed(buttonPanel)) {
            return;
        }
        updateEntryReadinessLabel();
        int thresholdFloor = getWallThresholdFloor();
        SignalWebSocketServer.OrderbookWallThreshold threshold =
                server.getOrderbookWallThreshold(symbol, thresholdFloor);
        JsonObject cap = server.entrySizeCap(symbol);
        long largest = cap.get("largestOrderSize").getAsLong();
        int required = cap.get("requiredOrderSize").getAsInt();
        double cappedR = cap.get("maxRiskMultiple").getAsDouble();
        boolean strict = BookmapSizeCap.mode(cap) == Mode.STRICT;
        boolean blocked = strict && !BookmapSizeCap.liquidityQualified(cap);
        boolean processingProblem = cap.has("processingDelayed") && cap.get("processingDelayed").getAsBoolean();
        wallThresholdLabel.setBackground(blocked ? new Color(255, 220, 220)
                : processingProblem ? new Color(255, 239, 194) : THRESHOLD_BACKGROUND);
        wallThresholdLabel.setForeground(blocked ? new Color(150, 20, 20) : THRESHOLD_TEXT_COLOR);
        String capText = liquidityStatusText(cap);
        String capDescription = !BookmapSizeCap.liquidityRequired(cap) && BookmapSizeCap.mode(cap) != Mode.NORMAL_1R
                ? "Liquidity entry requirement disabled from 09:35 New York time (five minutes after market open)."
                : BookmapSizeCap.mode(cap) == Mode.NORMAL_1R
                ? "Normal mode: 1R total risk ceiling; existing position and pending entries consume this budget. No qualifying wall fills required."
                : "Single wall: executions at one wall episode or a single historical trade since market open. "
                + "Best 2s: session's largest same-side total across prices in a rolling two-second window; "
                + String.format(Locale.US, "each wall episode (or historical print without depth) must execute at least %,d shares inside that window. ", BookmapSizeCap.rollingContributorMinimum(required))
                + "No price-distance limit. Canceled size does not count. "
                + (strict ? String.format(Locale.US, "Either rule reaching %,d executed shares satisfies liquidity until the requirement ends at 09:35 New York time. ", required)
                        : String.format(Locale.US, "%.0f / %,d = %.6fR total risk ceiling; existing position and pending entries consume this budget. ", BookmapSizeCap.qualifyingSize(cap), required, cappedR));
        if (cap.has("largestOrderPrice")) {
            String observed = java.time.Instant.ofEpochMilli(cap.get("largestOrderObservedAt").getAsLong())
                    .atZone(java.time.ZoneId.of("America/New_York"))
                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS z", Locale.US));
            capDescription += String.format(Locale.US, " Counted %s: %,d executed shares at %.4f, filled through %s.",
                    cap.get("largestOrderSide").getAsString(), largest, cap.get("largestOrderPrice").getAsDouble(), observed);
        }
        if (cap.has("rollingOrderObservedAt")) {
            String observed = java.time.Instant.ofEpochMilli(cap.get("rollingOrderObservedAt").getAsLong())
                    .atZone(java.time.ZoneId.of("America/New_York"))
                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS z", Locale.US));
            capDescription += String.format(Locale.US, " Best 2s %s: %,d shares from %,d contributors, window ending %s.",
                    cap.get("rollingOrderSide").getAsString(), (long) BookmapSizeCap.rollingSize(cap),
                    cap.get("rollingContributorCount").getAsInt(), observed);
        }
        wallThresholdLabel.setToolTipText(capDescription);
        wallThresholdLabel.getAccessibleContext().setAccessibleDescription(capDescription);
        if (!threshold.isAvailable()) {
            wallThresholdLabel.setText(VerticalWindowLayout.wrapHtml("Wall: waiting<br>"
                    + capText + "<br>" + getRegularSessionHighLowText(), CONTENT_WIDTH - 32));
            return;
        }

        double volume = server.premarketShareVolume(symbol);
        String source = Double.isFinite(volume) ? "Schwab + Massive premarket (excl. avg-price): " + String.format(java.util.Locale.US, "%,.0f", volume) + " shares"
                : "Premarket: " + server.premarketVolumeUnavailableReason(symbol) + "; default 5K";
        wallThresholdLabel.setText(VerticalWindowLayout.wrapHtml("Wall: " + formatShareSize(threshold.getEffectiveMinSize())
                + "<br>" + source + "<br>" + capText + "<br>" + getRegularSessionHighLowText(), CONTENT_WIDTH - 32));
    }

    private String getRegularSessionHighLowText() {
        return server.describeRegularSessionHighLow(symbol);
    }

    private static void registerShiftTracker(TradeButtonWindow window) {
        OPEN_WINDOWS.add(window);
        ensureShiftStateListener();
    }

    private static void unregisterShiftTracker(TradeButtonWindow window) {
        OPEN_WINDOWS.remove(window);
        if (!OPEN_WINDOWS.isEmpty()) {
            return;
        }
        synchronized (SHIFT_LISTENER_LOCK) {
            if (!OPEN_WINDOWS.isEmpty()) {
                return;
            }
            if (shiftStateListener != null) {
                Toolkit.getDefaultToolkit().removeAWTEventListener(shiftStateListener);
                shiftStateListener = null;
            }
            PRESSED_SHIFT_KEYS.clear();
            shiftPressed = false;
        }
    }

    private static void ensureShiftStateListener() {
        if (shiftStateListener != null) {
            return;
        }
        synchronized (SHIFT_LISTENER_LOCK) {
            if (shiftStateListener != null) {
                return;
            }
            shiftStateListener = event -> {
                if (!(event instanceof KeyEvent)) {
                    return;
                }
                KeyEvent keyEvent = (KeyEvent) event;
                if (keyEvent.getKeyCode() != KeyEvent.VK_SHIFT) {
                    return;
                }
                if (keyEvent.getID() == KeyEvent.KEY_PRESSED) {
                    PRESSED_SHIFT_KEYS.add(shiftKeyId(keyEvent));
                    setShiftPressed(true);
                } else if (keyEvent.getID() == KeyEvent.KEY_RELEASED) {
                    PRESSED_SHIFT_KEYS.remove(shiftKeyId(keyEvent));
                    setShiftPressed(!PRESSED_SHIFT_KEYS.isEmpty());
                }
            };
            Toolkit.getDefaultToolkit().addAWTEventListener(shiftStateListener, AWTEvent.KEY_EVENT_MASK);
        }
    }

    private static String shiftKeyId(KeyEvent event) {
        return event.getKeyCode() + ":" + event.getKeyLocation();
    }

    private static void setShiftPressed(boolean pressed) {
        shiftPressed = pressed;
        SwingUtilities.invokeLater(() -> {
            for (TradeButtonWindow window : OPEN_WINDOWS) {
                if (!window.disposed) {
                    window.updateModeLabel(pressed);
                }
            }
        });
    }

    private void sendTradeButtonMessage(TradebookButtonGroup tradebook, String entryMethod, boolean useMarketOrder) {
        String orderType = useMarketOrder ? "market" : "breakout";
        JsonObject json = new JsonObject();
        json.addProperty("type", "custom_button_click");
        BookmapPriceNormalizer.addWirePriceUnit(json);
        json.addProperty("symbol", symbol);
        json.addProperty("button_id", tradebook.getId() + ":" + entryMethod + ":" + orderType);
        json.addProperty("button_name", (useMarketOrder ? "Mkt: " : "Breakout: ") + tradebook.getLabel() + ": " + entryMethod);
        json.addProperty("use_market_order", useMarketOrder);
        json.addProperty("order_type", orderType);
        json.addProperty("sideIsLong", tradebook.isLong());
        json.addProperty("tradebook_id", tradebook.getTradebookId());
        json.addProperty("tradebook_name", tradebook.getTradebookName());
        json.addProperty("entry_method", entryMethod);
        String retestWarning = getRetestWarning(tradebook.isLong(), entryRetestState);
        if (!retestWarning.isEmpty()) {
            json.addProperty("retest_warning", retestWarning);
        }
        boolean retestBlocked = isRetestBlocked(tradebook.isLong(), entryRetestState);
        json.addProperty("retest_blocked", retestBlocked);
        json.addProperty("timestamp", System.currentTimeMillis());
        if (useMarketOrder) {
            Double estimatedEntryPrice = server.getMarketEntryEstimate(symbol, tradebook.isLong());
            if (estimatedEntryPrice != null) {
                json.addProperty("estimated_entry_price", estimatedEntryPrice);
            }
        }
        server.appendRegularSessionHighLow(symbol, json);
        PluginLog.detail(symbol, "Button clicked " + orderType + " " + tradebook.getLabel() + " " + entryMethod
                + "; requesting native action");
        server.dispatchTradingAction(json);
    }

    private void sendHotkeyButtonMessage(String buttonId, String buttonName, String keyCode, boolean shiftKey) {
        HotkeyButtonAction.send(server, symbol, buttonId, buttonName, keyCode, shiftKey);
    }

    private void recordButtonGesture(String message) {
        if (message.startsWith("Button mouse-down") || message.startsWith("Button gesture cancelled"))
            PluginLog.action(symbol, message);
        else PluginLog.detail(symbol, message);
    }

    private int getWallThresholdFloor() {
        try {
            return Math.max(0, wallThresholdFloorSupplier.getAsInt());
        } catch (RuntimeException e) {
            return WallThresholdConfig.DEFAULT_THRESHOLD_FLOOR;
        }
    }

    private String formatPrice(double price) {
        if (!Double.isFinite(price) || price <= 0) {
            return "";
        }
        return String.format("%.2f", price);
    }

    private String formatQuantity(double quantity) {
        if (Math.abs(quantity - Math.rint(quantity)) < 0.00001) {
            return String.format(Locale.US, "%.0f", quantity);
        }
        return String.format(Locale.US, "%.2f", quantity);
    }

    private static String formatShareSize(long size) {
        if (size >= 1_000_000) {
            return formatCompactSize(size, 1_000_000, "M");
        }
        if (size >= 1_000) {
            return formatCompactSize(size, 1_000, "K");
        }
        return Long.toString(size);
    }

    private static String formatCompactSize(long size, int unit, String suffix) {
        if (size % unit == 0) {
            return (size / unit) + suffix;
        }
        return String.format(Locale.US, "%.1f%s", size / (double) unit, suffix);
    }

    static String formatLargestSizes(List<Integer> sizes) {
        if (sizes == null || sizes.isEmpty()) {
            return "n/a";
        }
        StringBuilder text = new StringBuilder();
        for (Integer size : sizes) {
            if (text.length() > 0) {
                text.append('/');
            }
            text.append(formatShareSize(size == null ? 0 : size));
        }
        return text.toString();
    }

    static String getRetestWarning(
            boolean longEntry, SignalWebSocketServer.EntryRetestState state) {
        if (state == null || !state.isEntryRetestPending(longEntry)) {
            return "";
        }
        return longEntry ? "wait for bid retest" : "wait for offer retest";
    }

    static boolean isRetestBlocked(
            boolean longEntry, SignalWebSocketServer.EntryRetestState state) {
        return state != null && state.isEntryRetestBlocked(longEntry);
    }

    private static String formatPercentile(double percentile) {
        if (Math.abs(percentile - Math.rint(percentile)) < 0.00001) {
            return String.format(Locale.US, "%.0f", percentile);
        }
        return String.format(Locale.US, "%.1f", percentile);
    }

    public void dispose() {
        disposed = true;
        if (premarketPanel != null) SwingUtilities.invokeLater(() -> { if (premarketPanel != null) { premarketPanel.close(); premarketPanel = null; } });
        SwingUtilities.invokeLater(buttonRefresh::stop);
        if (hotkeyRiskPanel != null) hotkeyRiskPanel.dispose();
        if (wallThresholdTimer != null) {
            wallThresholdTimer.stop();
            wallThresholdTimer = null;
        }
        unregisterShiftTracker(this);
        server.unregisterTradeButtonConfigListener(symbol, buttonConfigListener);
        server.unregisterCorePlanConfigListener(symbol, corePlanConfigListener);
        server.unregisterEntryRetestStateListener(symbol, entryRetestStateListener);
        connectionStatus.removeListener(connectionStatusListener);
        SwingUtilities.invokeLater(() -> {
            closeCorePlanDialog();
            if (frame != null) {
                frame.dispose();
                frame = null;
            }
            buttonPanel = null;
            shiftModeLabel = null;
            wallThresholdLabel = null;
            schwabStatusLabel = null;
            massiveHistoryStatusLabel = null;
            massiveStreamStatusLabel = null;
            longEntryButtons.clear();
            shortEntryButtons.clear();
        });
    }
}

package com.autosync;

import javax.swing.*;
import javax.swing.border.*;
import javax.swing.text.*;
import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * SyncDashboard — polished Swing GUI for non-technical users.
 *
 * Layout:
 *   ┌──────────────────────────────────────────────────────────────┐
 *   │  ⚡ Auto Backup & Sync  v3.0.0       ┃  ● IDLE — All good   │  gradient header
 *   │  📂  /source  →  /dest                                       │  path bar
 *   ├──────────────────────────────────────┬───────────────────────┤
 *   │  📋 Activity Log         [🗑 Clear]  │  📦 Files Backed Up   │
 *   │  10:01  +  hello.txt backed up       │       42              │
 *   │  10:02  ↑  report.pdf updated        │  ⚠  Issues:  0       │  center
 *   │                                      │  ⟳  Syncing:  1      │
 *   │                                      │  ⏱  Running: 04:22   │
 *   ├──────────────────────────────────────┴───────────────────────┤
 *   │  Current Operation  ·  bigfile.bin                           │  footer
 *   │  [████████████████████░░░░░░░]  78%   1.2 MB / 1.5 MB       │
 *   └──────────────────────────────────────────────────────────────┘
 */
public class SyncDashboard extends JFrame implements SyncObserver {

    // ── Colour palette ────────────────────────────────────────────────────────
    private static final Color BG_APP     = new Color(11,  12,  18);
    private static final Color BG_PANEL   = new Color(17,  18,  27);
    private static final Color BG_CARD    = new Color(24,  25,  38);
    private static final Color BG_HDR_L   = new Color(14,  15,  24);   // header gradient left
    private static final Color BG_HDR_R   = new Color(20,  22,  38);   // header gradient right
    private static final Color FG_PRIMARY = new Color(228, 230, 245);
    private static final Color FG_MID     = new Color(155, 160, 185);
    private static final Color FG_DIM     = new Color(90,  95,  120);
    private static final Color C_GREEN    = new Color(0,   210, 110);
    private static final Color C_BLUE     = new Color(55,  155, 255);
    private static final Color C_ORANGE   = new Color(255, 138, 28);
    private static final Color C_RED      = new Color(255, 58,  78);
    private static final Color C_ACCENT   = new Color(80,  138, 255);
    private static final Color C_BORDER   = new Color(38,  40,  58);
    private static final Color C_ROW_ALT  = new Color(20,  21,  32);   // zebra stripe
    private static final Color C_CONCEPT  = new Color(130, 90,  220);  // OS concept label
    private static final Color C_CONCEPT_DIM = new Color(80, 58, 140); // OS concept detail

    // ── Fonts ─────────────────────────────────────────────────────────────────
    private static final Font F_HEADER = new Font(Font.SANS_SERIF, Font.BOLD,  17);
    private static final Font F_BOLD   = new Font(Font.SANS_SERIF, Font.BOLD,  13);
    private static final Font F_SANS   = new Font(Font.SANS_SERIF, Font.PLAIN, 13);
    private static final Font F_SMALL  = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
    private static final Font F_MONO   = new Font(Font.MONOSPACED, Font.PLAIN, 12);
    private static final Font F_NUM    = new Font(Font.SANS_SERIF, Font.BOLD,  26);
    private static final Font F_TINY   = new Font(Font.SANS_SERIF, Font.PLAIN, 10);

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_DOC_CHARS = 100_000;

    // ── State (EDT only after construction) ───────────────────────────────────
    private int  statBackedUp = 0;
    private int  statIssues   = 0;
    private int  statActive   = 0;
    private final long startTime = System.currentTimeMillis();

    // Pulse animation for the status dot (toggled by a 500 ms Timer)
    private boolean dotBright = true;
    private boolean isWorking  = false;

    // Tracks current event so onTaskComplete can annotate the right concept
    private String  currentEventType      = "";
    private boolean progressConceptShown  = false;

    // ── Swing references ──────────────────────────────────────────────────────
    private final JTextPane      activityPane;
    private final StyledDocument activityDoc;

    private final JLabel statusDot;
    private final JLabel statusText;
    private final JLabel pathLabel;

    private final JLabel valBackedUp;
    private final JLabel valIssues;
    private final JLabel valActive;
    private final JLabel valUptime;

    private final JLabel       currentFileLabel;
    private final JProgressBar progressBar;

    // ── Constructor ───────────────────────────────────────────────────────────

    public SyncDashboard() {
        super("Auto Backup & Sync  —  Live Dashboard");
        setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
        setPreferredSize(new Dimension(1120, 700));
        getContentPane().setBackground(BG_APP);

        // Hint at antialiasing for macOS
        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");

        activityPane = buildActivityPane();
        activityDoc  = activityPane.getStyledDocument();

        statusDot  = lbl("●", C_GREEN, new Font(Font.SANS_SERIF, Font.BOLD, 14));
        statusText = lbl("IDLE  —  Watching for changes", FG_DIM, F_BOLD);
        pathLabel  = lbl("  Initialising…", FG_DIM, F_MONO);

        valBackedUp = lbl("0",     C_GREEN, F_NUM);
        valIssues   = lbl("0",     FG_DIM,  F_NUM);
        valActive   = lbl("0",     C_BLUE,  F_NUM);
        valUptime   = lbl("00:00", FG_MID,  F_NUM);

        currentFileLabel = lbl("  Waiting for file activity…", FG_DIM, F_SANS);
        progressBar      = buildProgressBar();

        setLayout(new BorderLayout());
        add(buildHeader(), BorderLayout.NORTH);
        add(buildCenter(), BorderLayout.CENTER);
        add(buildFooter(), BorderLayout.SOUTH);

        // 1-second uptime counter
        new Timer(1000, e -> tickUptime()).start();
        // 500-ms status dot pulse (only visible while syncing)
        new Timer(500, e -> tickPulse()).start();

        pack();
        setLocationRelativeTo(null);
        setVisible(true);

        appendLog("→", "Tool started — add, edit or delete files in the watched folder and they sync automatically.", C_ACCENT);
    }

    /** Feed real source/dest paths to the path bar. Safe to call from any thread. */
    public void setWatchedPaths(java.nio.file.Path source, java.nio.file.Path dest) {
        SwingUtilities.invokeLater(() ->
            pathLabel.setText("   " + source.toAbsolutePath()
                            + "   →   " + dest.toAbsolutePath()));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // SyncObserver — all callbacks marshalled to EDT
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public void onTaskStarted(String filename, String eventType) {
        String action = friendlyAction(eventType);
        SwingUtilities.invokeLater(() -> {
            appendLog(iconFor(eventType), action + "  ·  " + baseName(filename), colorFor(eventType));

            // ── OS Concept annotations ────────────────────────────────────────
            appendOsConcept("Interrupt-Driven I/O",
                "WatchService (kqueue/inotify) fired " + eventType
                + " — OS notifies us instantly, no polling loop needed");
            appendOsConcept("Thread Pool",
                "Task handed to a free worker thread — main watcher thread stays unblocked");
            if (!"DELETE".equals(eventType)) {
                appendOsConcept("Priority Scheduling",
                    "File size decides queue priority: <1 MB = CRITICAL  |  1–100 MB = NORMAL  |  >100 MB = BULK");
            }
            if ("MODIFY".equals(eventType)) {
                appendOsConcept("Event Debouncing",
                    "Rapid saves within 500 ms window collapsed into one event — prevents redundant copies");
            }

            currentFileLabel.setText("  " + action + ":   " + filename);
            progressBar.setIndeterminate(true);
            progressBar.setString("Working…");
            statActive++;
            valActive.setText(String.valueOf(statActive));
            isWorking = true;
            currentEventType     = eventType;
            progressConceptShown = false;
            badge("SYNCING", C_BLUE, statActive + " file(s) in progress");
        });
    }

    @Override
    public void onBytesMoved(String filename, long current, long total) {
        int    pct  = total > 0 ? (int)(current * 100L / total) : 0;
        String text = SyncStats.formatBytes(current) + " / " + SyncStats.formatBytes(total)
                    + "  (" + pct + "%)";
        SwingUtilities.invokeLater(() -> {
            progressBar.setIndeterminate(false);
            progressBar.setValue(pct);
            progressBar.setString(text);
            if (!progressConceptShown) {
                progressConceptShown = true;
                appendOsConcept("Semaphore (I/O Throttle)",
                    "Semaphore acquired — limits concurrent large-file copies to prevent disk overload");
                appendOsConcept("Buffered I/O",
                    "Data read/written in 64 KB chunks — reduces system call overhead vs byte-by-byte");
            }
        });
    }

    @Override
    public void onTaskComplete(String filename, boolean success, long bytesMoved) {
        String name  = baseName(filename);
        String size  = (success && bytesMoved > 0) ? "  ·  " + SyncStats.formatBytes(bytesMoved) : "";
        String msg   = success
                     ? name + " backed up successfully" + size
                     : name + " — could not be copied (check disk space or permissions)";
        Color  color = success ? C_GREEN : C_RED;

        SwingUtilities.invokeLater(() -> {
            appendLog(success ? "✓" : "✗", msg, color);

            // ── OS Concept annotations ────────────────────────────────────────
            if (success) {
                if ("DELETE".equals(currentEventType)) {
                    appendOsConcept("File System Operations",
                        "unlink() called on destination — deletion propagated to keep backup in sync");
                } else {
                    appendOsConcept("Write-Ahead Journal",
                        "Written to .synctmp first, then atomically renamed — crash-safe, no partial files");
                    appendOsConcept("SHA-256 Deduplication",
                        "Hash saved in state journal — if same file saved again, re-copy is skipped");
                }
            } else {
                appendOsConcept("Retry Manager (Exponential Back-off)",
                    "Will retry in 2^attempt seconds (2s, 4s, 8s) before giving up after 3 attempts");
            }

            statActive = Math.max(0, statActive - 1);
            valActive.setText(String.valueOf(statActive));
            if (success) {
                statBackedUp++;
                valBackedUp.setText(String.valueOf(statBackedUp));
            } else {
                statIssues++;
                valIssues.setText(String.valueOf(statIssues));
                valIssues.setForeground(C_RED);
            }
            progressBar.setIndeterminate(false);
            progressBar.setValue(success ? 100 : 0);
            progressBar.setString(success ? "Done ✓" : "Error — see activity log above");
            currentFileLabel.setText(success
                    ? "  Last backed up:   " + filename
                    : "  Problem with:   "   + filename);
            if (statActive == 0) {
                isWorking = false;
                dotBright = true;
                badge("IDLE", C_GREEN, statIssues > 0
                        ? statIssues + " issue(s) — scroll the log for details"
                        : "All files are up to date  ✓");
            }
        });
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Panel builders
    // ══════════════════════════════════════════════════════════════════════════

    private JPanel buildHeader() {
        // ── Gradient top bar ──────────────────────────────────────────────────
        JPanel top = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                GradientPaint gp = new GradientPaint(0, 0, BG_HDR_L, getWidth(), 0, BG_HDR_R);
                g2.setPaint(gp);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.dispose();
            }
        };
        top.setOpaque(false);
        top.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER),
                new EmptyBorder(10, 18, 10, 18)));

        // Left: logo + title + version
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        left.setOpaque(false);
        left.add(lbl("⚡", C_ACCENT, new Font(Font.SANS_SERIF, Font.BOLD, 22)));
        left.add(lbl("Auto Backup & Sync", FG_PRIMARY, F_HEADER));
        left.add(lbl("v3.0.0", FG_DIM, F_SMALL));
        left.add(lbl(" | ", new Color(48, 50, 72), F_BOLD));
        left.add(lbl("Live Dashboard", new Color(78, 82, 115), F_SMALL));

        // Right: rounded status pill
        JPanel pill = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(new Color(28, 30, 48));
                g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 22, 22));
                g2.setColor(C_BORDER);
                g2.draw(new RoundRectangle2D.Float(0, 0, getWidth() - 1, getHeight() - 1, 22, 22));
                g2.dispose();
            }
        };
        pill.setOpaque(false);
        pill.setBorder(new EmptyBorder(3, 10, 3, 14));
        pill.add(statusDot);
        pill.add(statusText);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        right.setOpaque(false);
        right.add(pill);

        top.add(left,  BorderLayout.WEST);
        top.add(right, BorderLayout.EAST);

        // ── Path bar ──────────────────────────────────────────────────────────
        JPanel pathBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 5)) {
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(13, 14, 21));
                g.fillRect(0, 0, getWidth(), getHeight());
            }
        };
        pathBar.setOpaque(false);
        pathBar.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER));
        pathBar.add(lbl("  📂", C_ACCENT, F_SANS));
        pathBar.add(pathLabel);

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.setBackground(BG_HDR_L);
        wrapper.add(top,     BorderLayout.NORTH);
        wrapper.add(pathBar, BorderLayout.SOUTH);
        return wrapper;
    }

    private JSplitPane buildCenter() {
        JSplitPane split = new JSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                buildActivityPanel(),
                buildStatsPanel());
        split.setDividerLocation(730);
        split.setDividerSize(3);
        split.setBackground(BG_APP);
        split.setBorder(null);
        return split;
    }

    private JPanel buildActivityPanel() {
        JScrollPane scroll = new JScrollPane(activityPane);
        scroll.setBackground(BG_PANEL);
        scroll.getViewport().setBackground(BG_PANEL);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(20);

        // header row
        JPanel hdr = new JPanel(new BorderLayout());
        hdr.setBackground(BG_APP);
        hdr.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER),
                new EmptyBorder(10, 16, 10, 16)));

        JPanel titleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        titleRow.setBackground(BG_APP);
        titleRow.add(lbl("📋", C_ACCENT, F_SANS));
        titleRow.add(lbl("Activity Log", FG_PRIMARY, F_BOLD));
        hdr.add(titleRow, BorderLayout.WEST);

        JButton clearBtn = makeButton("🗑  Clear log");
        clearBtn.addActionListener(e -> {
            try { activityDoc.remove(0, activityDoc.getLength()); }
            catch (BadLocationException ignored) {}
            appendLog("→", "Log cleared.", FG_DIM);
        });
        hdr.add(clearBtn, BorderLayout.EAST);

        JPanel pane = new JPanel(new BorderLayout());
        pane.setBackground(BG_PANEL);
        pane.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, C_BORDER));
        pane.add(hdr,    BorderLayout.NORTH);
        pane.add(scroll, BorderLayout.CENTER);
        return pane;
    }

    private JPanel buildStatsPanel() {
        JPanel cards = new JPanel(new GridLayout(4, 1, 0, 10));
        cards.setBackground(BG_APP);
        cards.setBorder(new EmptyBorder(8, 14, 8, 14));

        cards.add(statCard("Files Backed Up",   valBackedUp, C_GREEN,
                "📦", "Total files copied to your backup folder"));
        cards.add(statCard("Issues",            valIssues,   FG_DIM,
                "⚠",  "Files that could not be copied"));
        cards.add(statCard("Currently Syncing", valActive,   C_BLUE,
                "⟳",  "Files being processed right now"));
        cards.add(statCard("Running For",        valUptime,   FG_MID,
                "⏱",  "Time since the tool was started"));

        JPanel heading = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        heading.setBackground(BG_APP);
        heading.setBorder(new EmptyBorder(10, 6, 8, 0));
        heading.add(lbl("📊", C_ACCENT, F_SANS));
        heading.add(lbl("Summary", FG_PRIMARY, F_BOLD));

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.setBackground(BG_APP);
        wrapper.add(heading, BorderLayout.NORTH);
        wrapper.add(cards,   BorderLayout.CENTER);
        return wrapper;
    }

    /**
     * Rounded card with a coloured left-edge accent bar and a big stat number.
     *
     *  ┌─ ─────────────────────────────────┐
     *  ▌  📦  Files Backed Up          42   │
     *  ▌     Total files copied…            │
     *  └─ ─────────────────────────────────┘
     */
    private JPanel statCard(String title, JLabel valueLabel,
                            Color accent, String emoji, String subtitle) {
        JPanel card = new JPanel(new BorderLayout(0, 4)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                // card body
                g2.setColor(BG_CARD);
                g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 12, 12));
                // left accent stripe (4 px)
                g2.setColor(accent);
                g2.fillRect(0, 0, 4, getHeight());
                // card border
                g2.setColor(C_BORDER);
                g2.draw(new RoundRectangle2D.Float(0, 0, getWidth() - 1, getHeight() - 1, 12, 12));
                g2.dispose();
            }
        };
        card.setOpaque(false);
        card.setBorder(new EmptyBorder(12, 20, 12, 16));
        card.setToolTipText(subtitle);

        // Title row: emoji + label | big number (right)
        JPanel titleRow = new JPanel(new BorderLayout());
        titleRow.setOpaque(false);

        JPanel emojiTitle = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        emojiTitle.setOpaque(false);
        emojiTitle.add(lbl(emoji, accent,   F_BOLD));
        emojiTitle.add(lbl(title, FG_MID, F_SMALL));

        valueLabel.setHorizontalAlignment(SwingConstants.RIGHT);
        titleRow.add(emojiTitle,  BorderLayout.WEST);
        titleRow.add(valueLabel,  BorderLayout.EAST);

        card.add(titleRow,                       BorderLayout.CENTER);
        card.add(lbl("  " + subtitle, FG_DIM, F_TINY), BorderLayout.SOUTH);
        return card;
    }

    private JPanel buildFooter() {
        JPanel panel = new JPanel(new BorderLayout(0, 6));
        panel.setBackground(BG_APP);
        panel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, C_BORDER),
                new EmptyBorder(10, 18, 14, 18)));

        JPanel topRow = new JPanel(new BorderLayout());
        topRow.setBackground(BG_APP);
        topRow.add(lbl("Current Operation", FG_DIM, F_SMALL), BorderLayout.WEST);
        topRow.add(currentFileLabel, BorderLayout.EAST);

        panel.add(topRow,       BorderLayout.NORTH);
        panel.add(progressBar,  BorderLayout.SOUTH);
        return panel;
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Activity log — coloured per-line entries via StyledDocument
    // ══════════════════════════════════════════════════════════════════════════

    private void appendLog(String icon, String message, Color color) {
        try {
            if (activityDoc.getLength() > MAX_DOC_CHARS) {
                String raw = activityDoc.getText(0, activityDoc.getLength());
                int    cut = raw.indexOf('\n');
                if (cut >= 0) activityDoc.remove(0, cut + 1);
            }

            SimpleAttributeSet tsAttr = new SimpleAttributeSet();
            StyleConstants.setForeground(tsAttr, new Color(52, 56, 82));
            StyleConstants.setFontFamily(tsAttr, Font.MONOSPACED);
            StyleConstants.setFontSize(tsAttr, 11);

            SimpleAttributeSet icAttr = new SimpleAttributeSet();
            StyleConstants.setForeground(icAttr, color);
            StyleConstants.setBold(icAttr, true);
            StyleConstants.setFontFamily(icAttr, Font.SANS_SERIF);
            StyleConstants.setFontSize(icAttr, 13);

            SimpleAttributeSet msgAttr = new SimpleAttributeSet();
            StyleConstants.setForeground(msgAttr, blend(color, FG_PRIMARY, 0.25f));
            StyleConstants.setFontFamily(msgAttr, Font.SANS_SERIF);
            StyleConstants.setFontSize(msgAttr, 12);

            activityDoc.insertString(activityDoc.getLength(), ts() + "   ", tsAttr);
            activityDoc.insertString(activityDoc.getLength(), icon  + "   ", icAttr);
            activityDoc.insertString(activityDoc.getLength(), message + "\n", msgAttr);
            activityPane.setCaretPosition(activityDoc.getLength());
        } catch (BadLocationException ignored) {}
    }

    /** Appends a dimmed OS-concept annotation line below an activity entry. */
    private void appendOsConcept(String concept, String detail) {
        try {
            SimpleAttributeSet indent = new SimpleAttributeSet();
            StyleConstants.setForeground(indent, new Color(40, 32, 65));
            StyleConstants.setFontFamily(indent, Font.MONOSPACED);
            StyleConstants.setFontSize(indent, 11);

            SimpleAttributeSet label = new SimpleAttributeSet();
            StyleConstants.setForeground(label, C_CONCEPT);
            StyleConstants.setBold(label, true);
            StyleConstants.setFontFamily(label, Font.SANS_SERIF);
            StyleConstants.setFontSize(label, 11);

            SimpleAttributeSet det = new SimpleAttributeSet();
            StyleConstants.setForeground(det, C_CONCEPT_DIM);
            StyleConstants.setFontFamily(det, Font.SANS_SERIF);
            StyleConstants.setFontSize(det, 11);

            activityDoc.insertString(activityDoc.getLength(), "              ", indent);
            activityDoc.insertString(activityDoc.getLength(), "📚 " + concept, label);
            activityDoc.insertString(activityDoc.getLength(), "  —  " + detail + "\n", det);
            activityPane.setCaretPosition(activityDoc.getLength());
        } catch (BadLocationException ignored) {}
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Component factories
    // ══════════════════════════════════════════════════════════════════════════

    private JTextPane buildActivityPane() {
        JTextPane p = new JTextPane();
        p.setBackground(BG_PANEL);
        p.setForeground(FG_PRIMARY);
        p.setFont(F_MONO);
        p.setEditable(false);
        p.setCaretColor(C_ACCENT);
        p.setBorder(new EmptyBorder(10, 14, 10, 14));
        return p;
    }

    /** Custom-painted rounded progress bar with a gradient fill. */
    private JProgressBar buildProgressBar() {
        JProgressBar bar = new JProgressBar(0, 100) {
            @Override public void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

                int w = getWidth(), h = getHeight();

                // track
                g2.setColor(BG_CARD);
                g2.fill(new RoundRectangle2D.Float(0, 0, w, h, 10, 10));

                if (isIndeterminate()) {
                    // simple shimmer: animate a bright strip
                    int pos = (int)((System.currentTimeMillis() / 8) % (w + 60)) - 30;
                    GradientPaint shine = new GradientPaint(
                            pos, 0, new Color(60, 130, 255, 0),
                            pos + 60, 0, new Color(60, 130, 255, 160));
                    g2.clip(new RoundRectangle2D.Float(0, 0, w, h, 10, 10));
                    g2.setPaint(shine);
                    g2.fillRect(0, 0, w, h);
                } else if (getValue() > 0) {
                    int fw = (int)(getValue() / 100.0 * w);
                    GradientPaint gp = new GradientPaint(0, 0, C_BLUE, fw, 0, C_GREEN);
                    g2.clip(new RoundRectangle2D.Float(0, 0, w, h, 10, 10));
                    g2.setPaint(gp);
                    g2.fillRoundRect(0, 0, fw, h, 10, 10);
                }

                // border
                g2.setClip(null);
                g2.setColor(C_BORDER);
                g2.draw(new RoundRectangle2D.Float(0, 0, w - 1, h - 1, 10, 10));

                // label text
                if (isStringPainted() && getString() != null) {
                    g2.setColor(FG_PRIMARY);
                    g2.setFont(F_SMALL);
                    FontMetrics fm = g2.getFontMetrics();
                    int tx = (w - fm.stringWidth(getString())) / 2;
                    int ty = (h + fm.getAscent() - fm.getDescent()) / 2;
                    g2.drawString(getString(), tx, ty);
                }
                g2.dispose();
            }
        };
        bar.setStringPainted(true);
        bar.setString("Idle — no files being processed right now");
        bar.setOpaque(false);
        bar.setBorderPainted(false);
        bar.setPreferredSize(new Dimension(0, 26));
        // Kick a repaint every 40 ms so the indeterminate shimmer animates smoothly
        new Timer(40, e -> { if (bar.isIndeterminate()) bar.repaint(); }).start();
        return bar;
    }

    /** Rounded button with hover highlight. */
    private JButton makeButton(String text) {
        JButton b = new JButton(text) {
            @Override public void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(getModel().isRollover() ? new Color(38, 40, 62) : BG_CARD);
                g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 8, 8));
                g2.setColor(getModel().isRollover() ? C_ACCENT : C_BORDER);
                g2.draw(new RoundRectangle2D.Float(0, 0, getWidth() - 1, getHeight() - 1, 8, 8));
                g2.dispose();
                super.paintComponent(g);
            }
        };
        b.setFont(F_SMALL);
        b.setForeground(FG_MID);
        b.setContentAreaFilled(false);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setBorder(new EmptyBorder(5, 12, 5, 12));
        return b;
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Helpers
    // ══════════════════════════════════════════════════════════════════════════

    private void badge(String label, Color dotColor, String detail) {
        statusDot.setForeground(dotColor);
        Color textColor = ("IDLE".equals(label) && statIssues > 0) ? C_RED
                        :  "SYNCING".equals(label)                  ? C_BLUE
                        :                                             FG_DIM;
        statusText.setForeground(textColor);
        statusText.setText(label + "  —  " + detail);
    }

    private void tickUptime() {
        long s = (System.currentTimeMillis() - startTime) / 1000;
        valUptime.setText(String.format("%02d:%02d", s / 60, s % 60));
    }

    /** Pulses the status dot between bright and dim while syncing is active. */
    private void tickPulse() {
        if (!isWorking) return;
        dotBright = !dotBright;
        statusDot.setForeground(dotBright ? C_BLUE : new Color(30, 70, 130));
    }

    private static String friendlyAction(String e) {
        if ("CREATE".equals(e)) return "Backing up new file";
        if ("MODIFY".equals(e)) return "Updating backup";
        if ("DELETE".equals(e)) return "Removing from backup";
        return e;
    }

    private static String iconFor(String e) {
        if ("CREATE".equals(e)) return "+";
        if ("MODIFY".equals(e)) return "↑";
        if ("DELETE".equals(e)) return "−";
        return "·";
    }

    private static Color colorFor(String e) {
        if ("CREATE".equals(e)) return C_GREEN;
        if ("MODIFY".equals(e)) return C_BLUE;
        if ("DELETE".equals(e)) return C_ORANGE;
        return FG_DIM;
    }

    private static String baseName(String path) {
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return i >= 0 ? path.substring(i + 1) : path;
    }

    private static Color blend(Color a, Color b, float t) {
        return new Color(
            clamp((int)(a.getRed()   * t + b.getRed()   * (1 - t))),
            clamp((int)(a.getGreen() * t + b.getGreen() * (1 - t))),
            clamp((int)(a.getBlue()  * t + b.getBlue()  * (1 - t))));
    }

    private static int clamp(int v) { return Math.max(0, Math.min(255, v)); }

    private static JLabel lbl(String text, Color fg, Font font) {
        JLabel l = new JLabel(text);
        l.setForeground(fg);
        l.setFont(font);
        return l;
    }

    private static String ts() {
        return LocalTime.now().format(TIME_FMT);
    }
}

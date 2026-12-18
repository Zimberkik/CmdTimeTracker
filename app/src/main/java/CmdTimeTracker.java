import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.RECT;
import com.sun.jna.platform.win32.WinUser.WNDENUMPROC;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.Timer;

public class CmdTimeTracker {

    private static final String CONFIG_DIR = System.getenv("APPDATA") + "\\CmdTimeTracker";
    private static final String STATS_FILE = CONFIG_DIR + "\\stats.txt";
    private static final String BACKUP_FILE = CONFIG_DIR + "\\stats_backup.txt";
    private static final String CONFIG_FILE = CONFIG_DIR + "\\config.txt";
    private static final String DEBUG_FILE = CONFIG_DIR + "\\debug.txt";

    private static final long CHECK_SALT = 0x5A17C0DEL;
    private static final long MAX_TICK_DELTA_MS = 5000;      // больше — считаем сном/скачком часов
    private static final long SAVE_INTERVAL_MS = 10_000;     // основной файл
    private static final long BACKUP_INTERVAL_MS = 5 * 60_000; // бэкап

    private final Color[] bgColors = { new Color(0x1E, 0x1E, 0x1E), new Color(0xF0, 0xF0, 0xF0) };
    private final Color[] fgColors = { new Color(0xE8, 0xE8, 0xE8), new Color(0x22, 0x22, 0x22) };
    private final Color[] titleBgColors = { new Color(0x2D, 0x2D, 0x2D), new Color(0xE0, 0xE0, 0xE0) };
    private final Color[] titleTextColors = { new Color(0x88, 0x88, 0x88), new Color(0x66, 0x66, 0x66) };
    private final Color accentColor = new Color(0x4A, 0xA0, 0xE0);

    private int currentTheme = 0;
    private int posX = -1, posY = -1;

    private JWindow window;
    private JPanel titleBar;
    private JPanel contentPanel;
    private JLabel lblTotalTitle, lblTotalVal;
    private JLabel lblOpenTitle, lblOpenVal;
    private JButton themeBtn;

    private volatile long totalMs = 0;
    private volatile long openMs = 0;

    private volatile boolean isCmdAlive = false;
    private volatile boolean isCmdOpen = false;

    private volatile long lastTickTime = System.currentTimeMillis();
    private volatile long lastSaveTime = System.currentTimeMillis();
    private long lastBackupTime = 0;
    private Point initialClick;

    public static void main(String[] args) {
        boolean startup = false;
        for (String a : args) if ("--startup".equalsIgnoreCase(a)) startup = true;
        String envFlag = System.getenv("CMDTIMETRACKER_STARTUP");
        if ("1".equals(envFlag)) startup = true;

        final boolean startHidden = startup;
        SwingUtilities.invokeLater(() -> new CmdTimeTracker().init(startHidden));
    }

    private void init(boolean startHidden) {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) {}

        FilesCreate();
        loadData();

        window = new JWindow();
        window.setAlwaysOnTop(true);
        window.setSize(210, 125);
        window.getContentPane().setBackground(bgColors[currentTheme]);

        if (posX < 0 || posY < 0) {
            Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
            posX = screen.width - 230;
            posY = 50;
        }
        window.setLocation(posX, posY);

        window.getRootPane().setBorder(BorderFactory.createLineBorder(new Color(0x888888), 2));

        titleBar = new JPanel(new BorderLayout());
        titleBar.setBackground(titleBgColors[currentTheme]);
        titleBar.setPreferredSize(new Dimension(210, 28));
        titleBar.setBorder(BorderFactory.createEmptyBorder(0, 5, 0, 5));

        JLabel titleLabel = new JLabel("Время в CMD", SwingConstants.CENTER);
        titleLabel.setForeground(fgColors[currentTheme]);
        titleLabel.setFont(new Font("Segoe UI", Font.BOLD, 12));

        themeBtn = new JButton("🌓");
        themeBtn.setFocusable(false);
        themeBtn.setBorderPainted(false);
        themeBtn.setContentAreaFilled(false);
        themeBtn.setForeground(fgColors[currentTheme]);
        themeBtn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        themeBtn.addActionListener(e -> switchTheme());

        JButton closeBtn = new JButton("✕");
        closeBtn.setFocusable(false);
        closeBtn.setBorderPainted(false);
        closeBtn.setContentAreaFilled(false);
        closeBtn.setForeground(new Color(0xC0, 0x30, 0x30));
        closeBtn.setFont(new Font("Segoe UI", Font.BOLD, 14));
        closeBtn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        closeBtn.addActionListener(e -> {
            window.setVisible(false);
            saveData();
        });

        JPanel rightPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        rightPanel.setOpaque(false);
        rightPanel.add(themeBtn);
        rightPanel.add(closeBtn);

        titleBar.add(titleLabel, BorderLayout.CENTER);
        titleBar.add(rightPanel, BorderLayout.EAST);

        titleBar.addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) { initialClick = e.getPoint(); }
        });
        titleBar.addMouseMotionListener(new MouseMotionAdapter() {
            public void mouseDragged(MouseEvent e) {
                if (initialClick == null) return;
                int thisX = window.getLocation().x;
                int thisY = window.getLocation().y;
                int xMoved = e.getX() - initialClick.x;
                int yMoved = e.getY() - initialClick.y;
                window.setLocation(thisX + xMoved, thisY + yMoved);
            }
        });

        contentPanel = new JPanel(new GridLayout(2, 1, 0, 12));
        contentPanel.setBackground(bgColors[currentTheme]);
        contentPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        // БЛОК 1: ВСЕГО
        JPanel pTotal = new JPanel(new BorderLayout());
        pTotal.setOpaque(false);
        lblTotalTitle = new JLabel("ВСЕГО В CMD", SwingConstants.CENTER);
        lblTotalTitle.setForeground(titleTextColors[currentTheme]);
        lblTotalTitle.setFont(new Font("Segoe UI", Font.BOLD, 11));
        lblTotalVal = new JLabel("0 ч 0 мин", SwingConstants.CENTER);
        lblTotalVal.setForeground(fgColors[currentTheme]);
        lblTotalVal.setFont(new Font("Segoe UI", Font.PLAIN, 16));
        pTotal.add(lblTotalTitle, BorderLayout.NORTH);
        pTotal.add(lblTotalVal, BorderLayout.CENTER);

        // БЛОК 2: РАЗВЕРНУТО
        JPanel pOpen = new JPanel(new BorderLayout());
        pOpen.setOpaque(false);
        lblOpenTitle = new JLabel("ОКНО РАЗВЕРНУТО", SwingConstants.CENTER);
        lblOpenTitle.setForeground(titleTextColors[currentTheme]);
        lblOpenTitle.setFont(new Font("Segoe UI", Font.BOLD, 11));
        lblOpenVal = new JLabel("0 ч 0 мин", SwingConstants.CENTER);
        lblOpenVal.setForeground(fgColors[currentTheme]);
        lblOpenVal.setFont(new Font("Segoe UI", Font.PLAIN, 16));
        pOpen.add(lblOpenTitle, BorderLayout.NORTH);
        pOpen.add(lblOpenVal, BorderLayout.CENTER);

        contentPanel.add(pTotal);
        contentPanel.add(pOpen);

        window.add(titleBar, BorderLayout.NORTH);
        window.add(contentPanel, BorderLayout.CENTER);

        setupTray();
        updateUI();

        // Shutdown hook регистрируем ПОСЛЕ создания окна
        Runtime.getRuntime().addShutdownHook(new Thread(this::saveData));

        lastTickTime = System.currentTimeMillis();
        Timer pollTimer = new Timer("cmd-poll", true);
        pollTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                tick();
            }
        }, 0, 500);

        javax.swing.Timer uiTimer = new javax.swing.Timer(1000, e -> updateUI());
        uiTimer.start();

        if (!startHidden) window.setVisible(true);
    }

    private void updateUI() {
        long t = totalMs, o = openMs;
        long tH = (t / 1000) / 3600;
        long tM = ((t / 1000) % 3600) / 60;
        long oH = (o / 1000) / 3600;
        long oM = ((o / 1000) % 3600) / 60;

        lblTotalVal.setText(tH + " ч " + tM + " мин");
        lblOpenVal.setText(oH + " ч " + oM + " мин");
    }

    private void switchTheme() {
        currentTheme = (currentTheme + 1) % 2;
        window.getContentPane().setBackground(bgColors[currentTheme]);
        titleBar.setBackground(titleBgColors[currentTheme]);
        contentPanel.setBackground(bgColors[currentTheme]);

        for (Component c : titleBar.getComponents()) {
            if (c instanceof JLabel) c.setForeground(fgColors[currentTheme]);
            if (c instanceof JPanel) {
                for (Component c2 : ((JPanel) c).getComponents()) {
                    if (c2 instanceof JButton && c2 != themeBtn) c2.setForeground(new Color(0xC0, 0x30, 0x30));
                    else if (c2 instanceof JButton) c2.setForeground(fgColors[currentTheme]);
                }
            }
        }

        lblTotalTitle.setForeground(titleTextColors[currentTheme]);
        lblOpenTitle.setForeground(titleTextColors[currentTheme]);
        lblTotalVal.setForeground(fgColors[currentTheme]);
        lblOpenVal.setForeground(fgColors[currentTheme]);

        saveData();
    }

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            long deltaMs = now - lastTickTime;
            lastTickTime = now;

            if (deltaMs <= 0) return;
            if (deltaMs > MAX_TICK_DELTA_MS) { // сон/гибернация/перевод часов — не засчитываем
                debugLog("Скачок времени " + deltaMs + " мс — проигнорирован");
                return;
            }

            WindowState state = getCmdWindowState();
            isCmdAlive = state.isAlive;
            isCmdOpen = state.isOpen;

            if (isCmdAlive) totalMs += deltaMs;
            if (isCmdOpen) openMs += deltaMs;

            if (now - lastSaveTime >= SAVE_INTERVAL_MS) {
                saveData();
                lastSaveTime = now;
            }
        } catch (Throwable t) {
            debugLog("tick error: " + t); // таймер не умрёт
        }
    }

    private static class WindowState {
        boolean isAlive = false;
        boolean isOpen = false;
    }

    private WindowState getCmdWindowState() {
        final WindowState state = new WindowState();

        User32.INSTANCE.EnumWindows(new WNDENUMPROC() {
            @Override
            public boolean callback(HWND hWnd, com.sun.jna.Pointer lParam) {
                char[] className = new char[256];
                int len = User32.INSTANCE.GetClassName(hWnd, className, 256);
                if (len <= 0) return true;
                String cl = new String(className, 0, len).trim();

                if ("ConsoleWindowClass".equals(cl) || "CASCADIA_HOSTING_WINDOW_CLASS".equals(cl)) {
                    state.isAlive = true;

                    boolean isVisible = User32.INSTANCE.IsWindowVisible(hWnd);

                    RECT rect = new RECT();
                    User32.INSTANCE.GetWindowRect(hWnd, rect);
                    boolean isMinimized = (rect.left <= -30000);

                    if (isVisible && !isMinimized) {
                        state.isOpen = true;
                    }
                }
                return true;
            }
        }, null);

        return state;
    }

    private void setupTray() {
        if (!SystemTray.isSupported()) return;
        try {
            SystemTray tray = SystemTray.getSystemTray();
            int size = tray.getTrayIconSize().width;

            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(0x1E, 0x1E, 0x1E));
            g.fillRect(0, 0, size, size);
            g.setColor(accentColor);
            g.setFont(new Font("Consolas", Font.BOLD, size - 4));
            g.drawString(">_", 2, size - 4);
            g.dispose();

            PopupMenu menu = new PopupMenu();

            MenuItem showItem = new MenuItem("Открыть статистику");
            showItem.addActionListener(e -> SwingUtilities.invokeLater(() -> {
                window.setVisible(true);
                window.toFront();
            }));
            menu.add(showItem);

            TrayIcon trayIcon = new TrayIcon(img, "Cmd Time Tracker", menu);
            trayIcon.setImageAutoSize(true);

            trayIcon.addActionListener(e -> SwingUtilities.invokeLater(() -> {
                if (window.isVisible()) {
                    window.setVisible(false);
                    saveData();
                } else {
                    window.setVisible(true);
                    window.toFront();
                }
            }));

            tray.add(trayIcon);
        } catch (AWTException e) {
            debugLog("tray error: " + e);
        }
    }

    private void FilesCreate() {
        try { Files.createDirectories(Paths.get(CONFIG_DIR)); } catch (IOException ignored) {}
    }

    // ===================== НАДЁЖНОЕ ХРАНЕНИЕ =====================

    // Запись с принудительным сбросом на диск + атомарная замена
    private static void writeDurable(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (FileChannel ch = FileChannel.open(tmp,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer buf = ByteBuffer.wrap(data);
            while (buf.hasRemaining()) ch.write(buf);
            ch.force(true); // данные реально на диске, а не в кэше
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // Чтение с проверкой. null = файл битый/пустой/отсутствует
    private static long[] readStats(Path path) {
        try {
            if (!Files.exists(path) || Files.size(path) == 0) return null;
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(path)) { p.load(in); }
            String tm = p.getProperty("total_ms");
            String om = p.getProperty("open_ms");
            String cs = p.getProperty("check");
            if (tm == null || om == null) return null;
            long t = Long.parseLong(tm.trim());
            long o = Long.parseLong(om.trim());
            if (t < 0 || o < 0) return null;
            // старые файлы без check — принимаем
            if (cs != null && Long.parseLong(cs.trim()) != (t ^ o ^ CHECK_SALT)) return null;
            return new long[]{t, o};
        } catch (Exception e) {
            return null;
        }
    }

    private void quarantine(Path p) {
        try {
            if (Files.exists(p))
                Files.copy(p, p.resolveSibling(p.getFileName() + "." + System.currentTimeMillis() + ".corrupt"));
        } catch (Exception ignored) {}
    }

    private void loadData() {
        Path mainP = Paths.get(STATS_FILE);
        Path bakP = Paths.get(BACKUP_FILE);
        long[] m = readStats(mainP);
        long[] b = readStats(bakP);

        long[] best = m;
        if (best == null || (b != null && b[0] > best[0])) best = b;

        if (best != null) {
            totalMs = best[0];
            openMs = best[1];
            if (m == null) debugLog("stats.txt битый → загружено из BACKUP: " + best[0] + " мс");
            else if (best == b) debugLog("BACKUP оказался больше основного → загружено из BACKUP: " + best[0] + " мс");
        } else if (Files.exists(mainP) || Files.exists(bakP)) {
            quarantine(mainP);
            quarantine(bakP);
            debugLog("ОБА файла битые! Копии сохранены как *.corrupt");
        }

        try {
            Path configPath = Paths.get(CONFIG_FILE);
            if (Files.exists(configPath)) {
                Properties c = new Properties();
                try (InputStream in = Files.newInputStream(configPath)) { c.load(in); }
                posX = Integer.parseInt(c.getProperty("posX", "-1").trim());
                posY = Integer.parseInt(c.getProperty("posY", "-1").trim());
                currentTheme = Integer.parseInt(c.getProperty("theme", "0").trim());
                if (currentTheme < 0 || currentTheme > 1) currentTheme = 0;
            }
        } catch (Exception e) {
            debugLog("config load error: " + e);
        }
    }

    private synchronized void saveData() {
        try {
            long t = totalMs, o = openMs;
            Properties p = new Properties();
            p.setProperty("total_ms", String.valueOf(t));
            p.setProperty("open_ms", String.valueOf(o));
            p.setProperty("check", String.valueOf(t ^ o ^ CHECK_SALT));
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            p.store(bos, "Cmd Time Stats");
            byte[] data = bos.toByteArray();

            writeDurable(Paths.get(STATS_FILE), data);

            long now = System.currentTimeMillis();
            if (now - lastBackupTime >= BACKUP_INTERVAL_MS) { // бэкап НЕ синхронно с основным
                writeDurable(Paths.get(BACKUP_FILE), data);
                lastBackupTime = now;
            }
        } catch (Exception e) {
            debugLog("save stats error: " + e);
        }

        try {
            if (window != null) { // защита от NPE
                Properties cfg = new Properties();
                cfg.setProperty("posX", String.valueOf(window.getX()));
                cfg.setProperty("posY", String.valueOf(window.getY()));
                cfg.setProperty("theme", String.valueOf(currentTheme));
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                cfg.store(bos, "Cmd Time Config");
                writeDurable(Paths.get(CONFIG_FILE), bos.toByteArray());
            }
        } catch (Exception e) {
            debugLog("save config error: " + e);
        }
    }

    private void debugLog(String msg) {
        try {
            Files.write(Paths.get(DEBUG_FILE),
                    (new Date() + ": " + msg + "\r\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }
}

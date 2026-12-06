package io.github.saltasmr.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.WindowConstants;
import javax.swing.event.ListSelectionEvent;

import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.plugin.AsmrErrors;
import io.github.saltasmr.plugin.AsmrService;

/**
 * ASMR.ONE 浏览窗口（Swing，单例）。
 *
 * <p>布局：</p>
 * <ul>
 *   <li>北侧：搜索框、搜索/热门/最新、上一页/下一页与状态栏；</li>
 *   <li>中间：左侧作品列表（异步封面），右侧详情（封面、元数据、音频列表和播放按钮）。</li>
 * </ul>
 *
 * <p>线程约束：所有网络调用都通过 {@link AsmrService} 的后台线程执行，结果统一用
 * {@link SwingUtilities#invokeLater} 回到 EDT；关闭窗口只隐藏，不退出宿主。</p>
 *
 * <p>独立预览：直接运行 {@code java io.github.saltasmr.ui.AsmrWindow}，无需 Salt 宿主。</p>
 */
public final class AsmrWindow extends JFrame {

    private static final long serialVersionUID = 1L;

    /** 窗口标题。 */
    public static final String WINDOW_TITLE = "ASMR.ONE · Salt";
    private static final int WINDOW_WIDTH = 1200;
    private static final int WINDOW_HEIGHT = 760;
    private static final int DETAIL_COVER_SIZE = 200;

    private static final Object INSTANCE_LOCK = new Object();
    private static volatile AsmrWindow instance;

    private final AsmrService service;
    private final CoverCache covers;

    private final DefaultListModel<AsmrWork> workModel = new DefaultListModel<>();
    private final JList<AsmrWork> workList = new JList<>(workModel);
    private final DefaultListModel<AsmrAudioFile> audioModel = new DefaultListModel<>();
    private final JList<AsmrAudioFile> audioList = new JList<>(audioModel);

    private final JTextField searchField = new JTextField(26);
    private final JLabel statusLabel = new JLabel("就绪");
    private final JButton searchButton = new JButton("搜索");
    private final JButton popularButton = new JButton("热门");
    private final JButton latestButton = new JButton("最新");
    private final JButton previousButton = new JButton("上一页");
    private final JButton nextButton = new JButton("下一页");
    private final JLabel accountLabel = new JLabel("未登录");
    private final JButton accountButton = new JButton("登录");

    private final JLabel detailCover = new JLabel();
    private final JTextArea detailTitle = new JTextArea(2, 24);
    private final JTextArea detailMeta = new JTextArea(5, 24);
    private final JButton playAllButton = new JButton("播放全部");
    private final JButton playSelectedButton = new JButton("播放选中");
    private final JButton refreshDetailButton = new JButton("刷新详情");

    private JSplitPane splitPane;

    private AsmrWorkDetail currentDetail;
    private int page = 1;
    private boolean hasNext;
    private boolean busy;
    private String mode = "latest";
    private String keyword = "";
    private long requestGeneration;
    private long detailGeneration;
    private String pageSummary = "";

    private AsmrWindow(AsmrService service) {
        super(WINDOW_TITLE);
        if (service == null) {
            throw new IllegalArgumentException("service 不能为空");
        }
        this.service = service;
        this.covers = new CoverCache(service);

        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                // 只隐藏，不退出 Salt。
                setVisible(false);
            }
        });

        setContentPane(buildContent());
        Dimension screen = java.awt.Toolkit.getDefaultToolkit().getScreenSize();
        int width = Math.min(WINDOW_WIDTH, Math.max(920, screen.width - 80));
        int height = Math.min(WINDOW_HEIGHT, Math.max(600, screen.height - 80));
        setSize(width, height);
        setMinimumSize(new Dimension(920, 600));
        setLocationRelativeTo(null);
        SwingUtilities.invokeLater(() -> splitPane.setDividerLocation(0.42));

        workList.setCellRenderer(new AsmrWorkRenderer(covers));
        workList.setFixedCellHeight(84);
        workList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        workList.getSelectionModel().addListSelectionListener(this::onWorkSelected);
        workList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                if (event.getClickCount() == 2) {
                    playAll();
                }
            }
        });
        audioList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        audioList.setCellRenderer(new AudioFileRenderer());

        searchButton.addActionListener(event -> triggerSearch());
        searchField.addActionListener(event -> triggerSearch());
        popularButton.addActionListener(event -> {
            mode = "popular";
            keyword = "";
            loadPage(1);
        });
        latestButton.addActionListener(event -> {
            mode = "latest";
            keyword = "";
            loadPage(1);
        });
        previousButton.addActionListener(event -> {
            if (page > 1) {
                loadPage(page - 1);
            }
        });
        nextButton.addActionListener(event -> {
            if (hasNext) {
                loadPage(page + 1);
            }
        });
        playAllButton.addActionListener(event -> playAll());
        playSelectedButton.addActionListener(event -> playSelected());
        accountButton.addActionListener(event -> onAccountButton());
        refreshDetailButton.addActionListener(event -> {
            AsmrWorkDetail detail = currentDetail;
            if (detail != null && detail.work() != null) {
                loadDetail(detail.work());
            }
        });

        if ("popular".equals(service.defaultOrder())) {
            mode = "popular";
        }
        if (service.isPreview()) {
            setStatus("预览模式：内置示例数据，未连接 ASMR.ONE 与 Salt 播放。");
        }
        setDetailControlsEnabled(false);
        updateAccountButton();
        loadPage(1);
    }

    // ------------------------------------------------------------------
    // 对外入口
    // ------------------------------------------------------------------

    /**
     * 在 EDT 显示窗口；非 EDT 调用会同步等待窗口创建，便于把创建异常抛给调用方处理。
     */
    public static void showWindow(AsmrService service) {
        if (service == null) {
            throw new IllegalArgumentException("service 不能为空");
        }
        Runnable task = () -> {
            synchronized (INSTANCE_LOCK) {
                AsmrWindow current = instance;
                if (current == null || current.service != service) {
                    if (current != null) {
                        current.dispose();
                    }
                    current = new AsmrWindow(service);
                    instance = current;
                }
                current.setVisible(true);
                current.toFront();
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
            return;
        }
        try {
            SwingUtilities.invokeAndWait(task);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("创建窗口失败：" + AsmrErrors.describe(cause), cause);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("打开窗口被中断", interrupted);
        }
    }

    /** 插件停用时隐藏属于该服务的窗口；不影响其他服务创建的窗口。 */
    public static void closeForService(AsmrService service) {
        if (service == null) {
            return;
        }
        Runnable task = () -> {
            AsmrWindow current = instance;
            if (current != null && current.service == service) {
                current.setVisible(false);
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
        } else {
            SwingUtilities.invokeLater(task);
        }
    }

    /** 独立预览入口：不依赖 Salt 宿主，使用内置示例数据。 */
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Throwable ignored) {
                // 使用默认外观。
            }
            AsmrService preview = AsmrService.preview();
            AsmrWindow window = new AsmrWindow(preview);
            window.setVisible(true);
            String autoClose = System.getProperty("asmr.preview.autoCloseMs", "");
            if (!autoClose.isBlank()) {
                try {
                    int millis = Integer.parseInt(autoClose.trim());
                    if (millis > 0) {
                        Timer timer = new Timer(millis, event -> {
                            window.dispose();
                            preview.close();
                            System.exit(0);
                        });
                        timer.setRepeats(false);
                        timer.start();
                    }
                } catch (NumberFormatException ignored) {
                    // 非数字时不自动关闭。
                }
            }
        });
    }

    @Override
    public void dispose() {
        covers.clear();
        super.dispose();
        synchronized (INSTANCE_LOCK) {
            if (instance == this) {
                instance = null;
            }
        }
    }

    // ------------------------------------------------------------------
    // 界面构建
    // ------------------------------------------------------------------

    private JPanel buildContent() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        root.add(buildTopBar(), BorderLayout.NORTH);
        splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, buildWorkPanel(), buildDetailPanel());
        splitPane.setResizeWeight(0.42);
        splitPane.setDividerLocation(0.42);
        splitPane.setContinuousLayout(true);
        splitPane.setBorder(null);
        root.add(splitPane, BorderLayout.CENTER);
        return root;
    }

    private JPanel buildTopBar() {
        JPanel bar = new JPanel(new BorderLayout(8, 6));

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        actions.add(new JLabel("搜索："));
        searchField.setToolTipText("输入关键词后按回车或点击“搜索”");
        actions.add(searchField);
        actions.add(searchButton);
        actions.add(popularButton);
        actions.add(latestButton);
        actions.add(Box.createHorizontalStrut(24));
        actions.add(previousButton);
        actions.add(nextButton);
        actions.add(Box.createHorizontalStrut(24));
        actions.add(accountLabel);
        actions.add(accountButton);

        JPanel statusRow = new JPanel(new BorderLayout(8, 0));
        statusLabel.setBorder(BorderFactory.createEmptyBorder(2, 4, 0, 0));
        statusRow.add(statusLabel, BorderLayout.CENTER);
        JLabel hint = new JLabel("双击作品可直接播放全部 · 账号可在页面内登录");
        hint.setForeground(new Color(0x80, 0x80, 0x80));
        statusRow.add(hint, BorderLayout.EAST);

        bar.add(actions, BorderLayout.NORTH);
        bar.add(statusRow, BorderLayout.SOUTH);
        return bar;
    }

    private JScrollPane buildWorkPanel() {
        JScrollPane scroll = new JScrollPane(workList);
        scroll.setBorder(BorderFactory.createTitledBorder("作品列表"));
        scroll.setMinimumSize(new Dimension(300, 200));
        scroll.setPreferredSize(new Dimension(480, 600));
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        return scroll;
    }

    private JPanel buildDetailPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBorder(BorderFactory.createTitledBorder("作品详情"));
        panel.setMinimumSize(new Dimension(460, 240));
        panel.add(buildDetailHeader(), BorderLayout.NORTH);

        JScrollPane audioScroll = new JScrollPane(audioList);
        audioScroll.setBorder(BorderFactory.createTitledBorder("音频文件"));
        audioScroll.getVerticalScrollBar().setUnitIncrement(24);
        panel.add(audioScroll, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(playAllButton);
        buttons.add(playSelectedButton);
        buttons.add(refreshDetailButton);
        panel.add(buttons, BorderLayout.SOUTH);
        return panel;
    }

    private JPanel buildDetailHeader() {
        JPanel header = new JPanel(new BorderLayout(12, 0));

        detailCover.setPreferredSize(new Dimension(DETAIL_COVER_SIZE, DETAIL_COVER_SIZE));
        detailCover.setMinimumSize(new Dimension(DETAIL_COVER_SIZE, DETAIL_COVER_SIZE));
        detailCover.setOpaque(true);
        detailCover.setBackground(new Color(0xF2, 0xF2, 0xF2));
        detailCover.setHorizontalAlignment(JLabel.CENTER);
        detailCover.setVerticalAlignment(JLabel.CENTER);
        detailCover.setIcon(covers.placeholder(DETAIL_COVER_SIZE));

        Font baseFont = new JLabel().getFont();
        detailTitle.setEditable(false);
        detailTitle.setOpaque(false);
        detailTitle.setLineWrap(true);
        detailTitle.setWrapStyleWord(true);
        detailTitle.setFocusable(false);
        detailTitle.setBorder(null);
        detailTitle.setColumns(16);
        detailTitle.setFont(baseFont.deriveFont(Font.BOLD, 18f));

        detailMeta.setEditable(false);
        detailMeta.setOpaque(false);
        detailMeta.setLineWrap(true);
        detailMeta.setWrapStyleWord(true);
        detailMeta.setFocusable(false);
        detailMeta.setBorder(null);
        detailMeta.setColumns(16);
        detailMeta.setFont(baseFont);

        JPanel info = new JPanel();
        info.setLayout(new BoxLayout(info, BoxLayout.Y_AXIS));
        info.add(detailTitle);
        info.add(Box.createVerticalStrut(6));
        info.add(detailMeta);

        header.add(detailCover, BorderLayout.WEST);
        header.add(info, BorderLayout.CENTER);
        return header;
    }

    // ------------------------------------------------------------------
    // 列表加载
    // ------------------------------------------------------------------

    private void triggerSearch() {
        String text = searchField.getText();
        if (text == null || text.isBlank()) {
            mode = "latest";
            keyword = "";
        } else {
            mode = "search";
            keyword = text.trim();
        }
        loadPage(1);
    }

    private void loadPage(int targetPage) {
        final int requestedPage = Math.max(1, targetPage);
        final long generation = ++requestGeneration;
        final String currentMode = mode;
        final String currentKeyword = keyword;

        setBusy(true, "正在加载作品…");
        CompletableFuture<AsmrPage<AsmrWork>> future;
        if ("popular".equals(currentMode)) {
            future = service.popularAsync(requestedPage);
        } else if ("search".equals(currentMode)) {
            future = service.searchAsync(currentKeyword, requestedPage);
        } else {
            future = service.listWorksAsync(requestedPage);
        }
        future.whenComplete((result, failure) -> SwingUtilities.invokeLater(() -> {
            if (generation != requestGeneration || service.isClosed()) {
                return;
            }
            setBusy(false, null);
            if (failure != null) {
                workModel.clear();
                hasNext = false;
                pageSummary = "";
                updatePager();
                clearDetail();
                showError("加载作品列表", failure, false);
                return;
            }
            applyPage(result);
        }));
    }

    private void applyPage(AsmrPage<AsmrWork> result) {
        if (result == null) {
            showError("加载作品列表", new IllegalStateException("服务器返回空结果"), false);
            return;
        }
        page = Math.max(1, result.page());
        hasNext = result.hasNext();
        List<AsmrWork> items = result.items();
        workModel.clear();
        for (AsmrWork work : items) {
            workModel.addElement(work);
        }
        long total = result.totalCount();
        pageSummary = "第 " + page + " 页"
                + (total >= 0 ? " · 共 " + total + " 条" : " · 本页 " + items.size() + " 条")
                + (service.isPreview() ? " · 预览模式" : "");
        updatePager();
        if (items.isEmpty()) {
            clearDetail();
            setStatus("没有找到作品。");
            return;
        }
        setStatus("已加载 " + items.size() + " 个作品。");
        workList.setSelectedIndex(0);
        workList.ensureIndexIsVisible(0);
    }

    private void onWorkSelected(ListSelectionEvent event) {
        if (event.getValueIsAdjusting()) {
            return;
        }
        AsmrWork selected = workList.getSelectedValue();
        if (selected != null) {
            loadDetail(selected);
        }
    }

    private void loadDetail(AsmrWork work) {
        if (work == null) {
            return;
        }
        final long generation = ++detailGeneration;
        setStatus("正在加载《" + abbreviate(work.title(), 24) + "》的详情…");
        service.detailAsync(work.id()).whenComplete((detail, failure) -> SwingUtilities.invokeLater(() -> {
            if (generation != detailGeneration || service.isClosed()) {
                return;
            }
            if (failure != null) {
                clearDetail();
                showError("加载作品详情", failure, false);
                return;
            }
            applyDetail(detail);
        }));
    }

    private void applyDetail(AsmrWorkDetail detail) {
        if (detail == null || detail.work() == null) {
            clearDetail();
            setStatus("作品详情不完整。");
            return;
        }
        currentDetail = detail;
        AsmrWork work = detail.work();
        String displayTitle = work.title().isBlank() ? "未命名作品" : work.title();
        detailTitle.setText(displayTitle);
        detailTitle.setCaretPosition(0);
        detailMeta.setText(metaText(work));
        detailMeta.setCaretPosition(0);

        audioModel.clear();
        for (AsmrAudioFile file : detail.audioFiles()) {
            audioModel.addElement(file);
        }
        setDetailControlsEnabled(!detail.audioFiles().isEmpty());
        if (!detail.audioFiles().isEmpty()) {
            audioList.setSelectedIndex(0);
        }

        String coverUrl = work.coverUrl();
        if (coverUrl == null || coverUrl.isBlank()) {
            coverUrl = work.thumbnailUrl();
        }
        if (coverUrl == null || coverUrl.isBlank()) {
            detailCover.setIcon(covers.placeholder(DETAIL_COVER_SIZE));
        } else {
            String targetUrl = coverUrl;
            ImageIcon cached = covers.cached(targetUrl, DETAIL_COVER_SIZE);
            if (cached != null) {
                detailCover.setIcon(cached);
            } else {
                detailCover.setIcon(covers.placeholder(DETAIL_COVER_SIZE));
                covers.request(targetUrl, DETAIL_COVER_SIZE, () -> {
                    AsmrWorkDetail current = currentDetail;
                    if (current == null || current.work() == null || current.work().id() != work.id()) {
                        return;
                    }
                    ImageIcon loaded = covers.cached(targetUrl, DETAIL_COVER_SIZE);
                    if (loaded != null) {
                        detailCover.setIcon(loaded);
                    }
                });
            }
        }
        setStatus("《" + abbreviate(displayTitle, 24) + "》共 "
                + detail.audioFiles().size() + " 个音频文件。");
    }

    private void clearDetail() {
        currentDetail = null;
        detailTitle.setText("");
        detailMeta.setText("");
        audioModel.clear();
        detailCover.setIcon(covers.placeholder(DETAIL_COVER_SIZE));
        setDetailControlsEnabled(false);
    }

    private void setDetailControlsEnabled(boolean enabled) {
        playAllButton.setEnabled(enabled);
        playSelectedButton.setEnabled(enabled);
        refreshDetailButton.setEnabled(enabled);
    }

    // ------------------------------------------------------------------
    // 播放
    // ------------------------------------------------------------------

    private void playAll() {
        if (currentDetail == null) {
            setStatus("请先选择要播放的作品。");
            return;
        }
        playAt(0);
    }

    private void playSelected() {
        if (currentDetail == null) {
            setStatus("请先选择要播放的作品。");
            return;
        }
        int selectedIndex = audioList.getSelectedIndex();
        if (selectedIndex < 0) {
            setStatus("请先在右侧选择要播放的音频文件。");
            return;
        }
        playAt(selectedIndex);
    }

    private void playAt(int startIndex) {
        AsmrWorkDetail detail = currentDetail;
        if (detail == null) {
            setStatus("请先选择要播放的作品。");
            return;
        }
        setBusy(true, "正在把曲目提交到 Salt 队列…");
        service.playWorkAsync(detail, startIndex).whenComplete((result, failure) ->
                SwingUtilities.invokeLater(() -> {
                    if (service.isClosed()) {
                        return;
                    }
                    setBusy(false, null);
                    if (failure != null) {
                        showError("播放", failure, true);
                        return;
                    }
                    setStatus(result == null ? "已提交到 Salt 播放队列。" : result);
                }));
    }

    // ------------------------------------------------------------------
    // 状态与工具
    // ------------------------------------------------------------------

    private void setBusy(boolean value, String status) {
        busy = value;
        searchButton.setEnabled(!value);
        popularButton.setEnabled(!value);
        latestButton.setEnabled(!value);
        searchField.setEnabled(!value);
        previousButton.setEnabled(!value && page > 1);
        nextButton.setEnabled(!value && hasNext);
        accountButton.setEnabled(!value);
        if (status != null) {
            setStatus(status);
        }
    }

    // ------------------------------------------------------------------
    // 登录 / 登出（Swing 降级窗口内的账号入口）
    // ------------------------------------------------------------------

    private void updateAccountButton() {
        boolean loggedIn;
        String name;
        try {
            loggedIn = service.accountLoggedIn();
            name = service.accountDisplayName();
        } catch (Throwable failure) {
            loggedIn = false;
            name = "";
        }
        accountLabel.setText(loggedIn ? (name.isBlank() ? "已登录" : name) : "未登录");
        accountButton.setText(loggedIn ? "登出" : "登录");
        accountButton.setToolTipText(loggedIn
                ? "退出 ASMR.ONE 账号"
                : "登录 ASMR.ONE 账号（原生页面顶部也有登录按钮）");
    }

    private void onAccountButton() {
        boolean loggedIn;
        try {
            loggedIn = service.accountLoggedIn();
        } catch (Throwable failure) {
            loggedIn = false;
        }
        if (loggedIn) {
            logoutAccount();
        } else {
            showLoginDialog();
        }
    }

    private void showLoginDialog() {
        JTextField userField = new JTextField(16);
        JPasswordField passwordField = new JPasswordField(16);
        JPanel panel = new JPanel(new GridLayout(0, 2, 8, 8));
        panel.add(new JLabel("用户名："));
        panel.add(userField);
        panel.add(new JLabel("密码："));
        panel.add(passwordField);
        int choice = JOptionPane.showConfirmDialog(this, panel, "登录 ASMR.ONE",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return;
        }
        String name = userField.getText() == null ? "" : userField.getText().trim();
        char[] secretChars = passwordField.getPassword();
        String password = new String(secretChars);
        java.util.Arrays.fill(secretChars, '\0');
        if (name.isEmpty() || password.isEmpty()) {
            setStatus("请输入用户名和密码。");
            return;
        }
        setBusy(true, "正在登录 ASMR.ONE…");
        // 密码只作为一次调用的参数；不保存、不打印、不进入状态栏。
        service.loginAsync(name, password).whenComplete((message, failure) ->
                SwingUtilities.invokeLater(() -> {
                    if (service.isClosed()) {
                        return;
                    }
                    setBusy(false, null);
                    if (failure != null) {
                        showError("登录", failure, true);
                        return;
                    }
                    updateAccountButton();
                    setStatus(message == null ? "登录成功。" : message);
                }));
    }

    private void logoutAccount() {
        setBusy(true, "正在退出登录…");
        service.logoutAsync().whenComplete((message, failure) ->
                SwingUtilities.invokeLater(() -> {
                    if (service.isClosed()) {
                        return;
                    }
                    setBusy(false, null);
                    if (failure != null) {
                        showError("登出", failure, true);
                        return;
                    }
                    updateAccountButton();
                    setStatus(message == null ? "已退出登录。" : message);
                }));
    }

    private void updatePager() {
        previousButton.setEnabled(!busy && page > 1);
        nextButton.setEnabled(!busy && hasNext);
    }

    private void setStatus(String message) {
        String text = message == null ? "" : message;
        if (pageSummary.isEmpty()) {
            statusLabel.setText(text);
        } else {
            statusLabel.setText(pageSummary + "    " + text);
        }
    }

    private void showError(String action, Throwable failure, boolean dialog) {
        String detail = AsmrErrors.describe(failure);
        String message = detail.contains("失败：") ? detail : action + "失败：" + detail;
        if (pageSummary.isEmpty()) {
            statusLabel.setText(message);
        } else {
            statusLabel.setText(pageSummary + "    " + message);
        }
        if (dialog) {
            try {
                JOptionPane.showMessageDialog(this, message, "ASMR.ONE", JOptionPane.ERROR_MESSAGE);
            } catch (Throwable ignored) {
                // 无图形环境或窗口已销毁时仅保留状态栏提示。
            }
        }
    }

    private static String metaText(AsmrWork work) {
        List<String> lines = new ArrayList<>();

        StringBuilder people = new StringBuilder();
        if (!work.circleName().isBlank()) {
            people.append("社团：").append(work.circleName());
        }
        if (!work.vas().isEmpty()) {
            if (!people.isEmpty()) {
                people.append("    ");
            }
            people.append("声优：").append(String.join("、", work.vas()));
        }
        if (!people.isEmpty()) {
            lines.add(people.toString());
        }

        StringBuilder stats = new StringBuilder();
        if (!work.releaseDate().isBlank()) {
            stats.append("发售：").append(work.releaseDate());
        }
        if (work.rateAverage() > 0) {
            if (!stats.isEmpty()) {
                stats.append("    ");
            }
            stats.append("评分：").append(String.format(Locale.ROOT, "%.1f", work.rateAverage()));
        }
        if (work.dlCount() > 0) {
            if (!stats.isEmpty()) {
                stats.append("    ");
            }
            stats.append("收藏：").append(work.dlCount());
        }
        if (!stats.isEmpty()) {
            lines.add(stats.toString());
        }

        StringBuilder tags = new StringBuilder();
        if (!work.tags().isEmpty()) {
            tags.append("标签：").append(String.join(" · ", work.tags()));
        }
        if (work.nsfw()) {
            if (!tags.isEmpty()) {
                tags.append("    ");
            }
            tags.append("【R18】");
        }
        if (work.hasSubtitle()) {
            if (!tags.isEmpty()) {
                tags.append("    ");
            }
            tags.append("【带字幕】");
        }
        if (!tags.isEmpty()) {
            lines.add(tags.toString());
        }

        if (work.id() > 0) {
            lines.add("作品 ID：" + work.id());
        }
        if (lines.isEmpty()) {
            return "暂无更多信息";
        }
        return String.join("\n", lines);
    }

    private static String abbreviate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, Math.max(0, maxLength - 1)) + "…";
    }

    private static String humanSize(long bytes) {
        if (bytes < 0) {
            return "大小未知";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double value = bytes / 1024.0;
        if (value < 1024) {
            return String.format(Locale.ROOT, "%.1f KB", value);
        }
        value /= 1024.0;
        if (value < 1024) {
            return String.format(Locale.ROOT, "%.1f MB", value);
        }
        return String.format(Locale.ROOT, "%.2f GB", value / 1024.0);
    }

    /** 音频文件列表渲染器，显示序号、文件名与大小。 */
    private static final class AudioFileRenderer extends DefaultListCellRenderer {
        private static final long serialVersionUID = 1L;

        @Override
        public Component getListCellRendererComponent(
                JList<?> list,
                Object value,
                int index,
                boolean isSelected,
                boolean cellHasFocus) {
            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (value instanceof AsmrAudioFile file) {
                String title = file.title() == null || file.title().isBlank() ? "未命名音轨" : file.title();
                setText((index + 1) + ". " + title + "    " + humanSize(file.size()));
            }
            return this;
        }
    }
}

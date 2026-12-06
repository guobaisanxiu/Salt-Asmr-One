package io.github.saltasmr.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.util.List;

import javax.swing.BorderFactory;
import javax.swing.ImageIcon;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.ListCellRenderer;

import io.github.saltasmr.asmr.AsmrWork;

/**
 * 作品列表自绘单元格：64×64 封面 + 标题 + 社团 + 标签。
 *
 * <p>封面通过 {@link CoverCache} 异步加载；未命中时先画占位图，加载完成后触发
 * {@code list.repaint()}，不阻塞 EDT。</p>
 */
final class AsmrWorkRenderer extends JPanel implements ListCellRenderer<AsmrWork> {

    private static final long serialVersionUID = 1L;
    private static final int COVER_SIZE = 64;

    private final CoverCache covers;
    private final JLabel coverLabel = new JLabel();
    private final JLabel titleLabel = new JLabel();
    private final JLabel circleLabel = new JLabel();
    private final JLabel tagsLabel = new JLabel();
    private final JPanel textPanel = new JPanel(new BorderLayout(0, 2));

    AsmrWorkRenderer(CoverCache covers) {
        super(new BorderLayout(10, 0));
        this.covers = covers;
        setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        setOpaque(true);

        coverLabel.setPreferredSize(new Dimension(COVER_SIZE, COVER_SIZE));
        coverLabel.setHorizontalAlignment(JLabel.CENTER);
        coverLabel.setVerticalAlignment(JLabel.CENTER);

        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 14f));
        tagsLabel.setForeground(new Color(0x70, 0x70, 0x70));
        circleLabel.setForeground(new Color(0x40, 0x40, 0x40));

        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(titleLabel, BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setOpaque(false);
        bottom.add(circleLabel, BorderLayout.NORTH);
        bottom.add(tagsLabel, BorderLayout.SOUTH);
        textPanel.setOpaque(false);
        textPanel.add(top, BorderLayout.NORTH);
        textPanel.add(bottom, BorderLayout.CENTER);

        add(coverLabel, BorderLayout.WEST);
        add(textPanel, BorderLayout.CENTER);
    }

    @Override
    public Component getListCellRendererComponent(
            JList<? extends AsmrWork> list,
            AsmrWork value,
            int index,
            boolean isSelected,
            boolean cellHasFocus) {
        if (value == null) {
            titleLabel.setText("");
            circleLabel.setText("");
            tagsLabel.setText("");
            coverLabel.setIcon(null);
            return this;
        }

        String coverUrl = chooseCover(value);
        ImageIcon icon = covers.cached(coverUrl, COVER_SIZE);
        if (icon == null) {
            covers.request(coverUrl, COVER_SIZE, list::repaint);
            icon = covers.placeholder(COVER_SIZE);
        }
        coverLabel.setIcon(icon);
        coverLabel.setText(null);

        titleLabel.setText(abbreviate(value.title(), 52));
        String circle = value.circleName() == null || value.circleName().isBlank()
                ? "未知社团"
                : value.circleName();
        StringBuilder meta = new StringBuilder("社团 · ").append(circle);
        if (value.nsfw()) {
            meta.append("    【R18】");
        }
        if (value.hasSubtitle()) {
            meta.append("    【带字幕】");
        }
        circleLabel.setText(meta.toString());
        tagsLabel.setText(tagText(value));

        if (isSelected) {
            setBackground(list.getSelectionBackground());
            titleLabel.setForeground(list.getSelectionForeground());
            circleLabel.setForeground(list.getSelectionForeground());
            tagsLabel.setForeground(list.getSelectionForeground());
        } else {
            setBackground(list.getBackground());
            titleLabel.setForeground(list.getForeground());
            circleLabel.setForeground(new Color(0x40, 0x40, 0x40));
            tagsLabel.setForeground(new Color(0x70, 0x70, 0x70));
        }
        setToolTipText(value.title());
        return this;
    }

    private static String chooseCover(AsmrWork work) {
        if (work.thumbnailUrl() != null && !work.thumbnailUrl().isBlank()) {
            return work.thumbnailUrl();
        }
        return work.coverUrl();
    }

    private static String tagText(AsmrWork work) {
        StringBuilder text = new StringBuilder();
        List<String> tags = work.tags();
        int limit = Math.min(tags.size(), 4);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                text.append(" · ");
            }
            text.append(tags.get(i));
        }
        List<String> vas = work.vas();
        if (!vas.isEmpty()) {
            if (!text.isEmpty()) {
                text.append("    ");
            }
            text.append("声优 · ").append(String.join("、", vas.subList(0, Math.min(2, vas.size()))));
        }
        return abbreviate(text.toString(), 64);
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
}

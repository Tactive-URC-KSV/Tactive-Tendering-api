package com.ksv.tactive.fileservice;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

record OcrTableGrid(int top, int headerBottom, int bottom, List<Integer> edges) {

    static List<OcrTableGrid> findCandidates(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        List<Rule> rules = horizontalRules(image);
        List<OcrTableGrid> candidates = new ArrayList<>();
        for (int i = 0; i + 1 < rules.size(); i++) {
            Rule top = rules.get(i);
            Rule headerBottom = rules.get(i + 1);
            int headerHeight = headerBottom.y() - top.y();
            if (top.y() > height / 2) break;
            if (headerHeight < height * 0.012 || headerHeight > height * 0.12
                    || !top.alignsWith(headerBottom, width)) continue;

            int sampleEnd = Math.min(height, headerBottom.y() + height / 18);
            List<Integer> edges = new ArrayList<>();
            edges.add(top.left());
            for (int x = top.left() + 1; x < top.right(); x++) {
                if (x - edges.get(edges.size() - 1) > width * 0.015
                        && top.right() - x > width * 0.015
                        && hasVerticalRule(image, x, headerBottom.y(), sampleEnd)) {
                    edges.add(x + 2);
                }
            }
            edges.add(top.right());
            if (edges.size() < 5 || edges.size() > 16) continue;

            Rule bottom = headerBottom;
            for (int j = i + 2; j < rules.size(); j++) {
                Rule rule = rules.get(j);
                if (top.alignsWith(rule, width)) bottom = rule;
            }
            if (bottom.y() > headerBottom.y()) {
                candidates.add(new OcrTableGrid(top.y(), headerBottom.y(), bottom.y(), edges));
            }
        }
        return candidates;
    }

    static OcrTableGrid continuation(BufferedImage image, List<Integer> edges, int previousWidth) {
        if (image.getWidth() != previousWidth) return null;
        List<Rule> rules = horizontalRules(image);
        if (rules.size() < 2) return null;

        Rule top = rules.get(0);
        int tolerance = image.getWidth() / 100;
        if (Math.abs(top.left() - edges.get(0)) > tolerance
                || Math.abs(top.right() - edges.get(edges.size() - 1)) > tolerance) return null;

        Rule bottom = rules.get(rules.size() - 1);
        if (!top.alignsWith(bottom, image.getWidth())) return null;
        int sampleEnd = Math.min(bottom.y(), top.y() + image.getHeight() / 15);
        for (int edge : edges.subList(1, edges.size() - 1)) {
            if (!hasVerticalRule(image, edge - 2, top.y(), sampleEnd)) return null;
        }
        return new OcrTableGrid(top.y(), top.y(), bottom.y(), edges);
    }

    private static List<Rule> horizontalRules(BufferedImage image) {
        List<Rule> rules = new ArrayList<>();
        for (int y = 0; y < image.getHeight(); y++) {
            Rule rule = widestRule(image, y);
            if (rule == null) continue;
            if (!rules.isEmpty() && y <= rules.get(rules.size() - 1).y() + 1) {
                rules.set(rules.size() - 1, rule);
            } else {
                rules.add(rule);
            }
        }
        return rules;
    }

    int dividerStart(BufferedImage image, int edge) {
        for (int y = top + 3; y < headerBottom - 4; y++) {
            if (hasVerticalRule(image, edge - 2, y, headerBottom)) return y;
        }
        return headerBottom;
    }

    List<Integer> rowEdges(BufferedImage image) {
        Rule table = new Rule(edges.getFirst(), edges.getLast(), top);
        return horizontalRules(image).stream()
                .filter(rule -> rule.y() >= top && rule.y() <= bottom)
                .filter(rule -> table.alignsWith(rule, image.getWidth()))
                .map(Rule::y)
                .toList();
    }

    private static Rule widestRule(BufferedImage image, int y) {
        int minimumLength = (int) (image.getWidth() * 0.50);
        Rule widest = null;
        int start = 0;
        for (int x = 0; x <= image.getWidth(); x++) {
            if (x < image.getWidth() && dark(image, x, y)) continue;
            if (x - start >= minimumLength && (widest == null || x - start > widest.right() - widest.left())) {
                widest = new Rule(start, x - 1, y);
            }
            start = x + 1;
        }
        return widest;
    }

    private static boolean hasVerticalRule(BufferedImage image, int x, int start, int end) {
        int darkPixels = 0;
        for (int y = start; y < end; y++) {
            if (dark(image, x, y) || dark(image, x + 1, y) || dark(image, x + 2, y)) darkPixels++;
        }
        return darkPixels >= (end - start) * 0.92;
    }

    private static boolean dark(BufferedImage image, int x, int y) {
        return (image.getRGB(x, y) & 0xff) < 128;
    }

    private record Rule(int left, int right, int y) {
        boolean alignsWith(Rule other, int width) {
            return Math.abs(left - other.left) < width * 0.015
                    && Math.abs(right - other.right) < width * 0.015;
        }
    }
}

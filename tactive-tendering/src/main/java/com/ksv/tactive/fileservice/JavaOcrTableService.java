package com.ksv.tactive.fileservice;

import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.Word;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.awt.image.BufferedImage;
import java.awt.Rectangle;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class JavaOcrTableService {

    private static final Pattern CODE_IN_DESC = Pattern.compile(
            "(?i)^([a-z]{1,3}|\\d+(?:\\.\\d+)*)[.)\\s]+(.*)$");

    private static boolean isValidExtractedCode(
            String code, String restDesc, String uom, String qty, String rate) {
        if (code == null || code.isBlank() || restDesc == null || restDesc.isBlank()) {
            return false;
        }
        String cleanCode = code.trim();
        boolean hasData = (uom != null && !uom.isBlank() && !uom.matches("[-–—]+"))
                || (qty != null && !qty.isBlank() && !qty.matches("[-–—]+"))
                || (rate != null && !rate.isBlank() && !rate.matches("[-–—]+"));
        if (cleanCode.matches("^\\d+(\\.\\d+)*$")) {
            if (cleanCode.contains(".")) {
                return true;
            }
            if (!hasData) {
                return false;
            }
            String lowerRest = restDesc.toLowerCase(Locale.ROOT);
            if (lowerRest.matches("^(?:mm|cm|m|m2|m3|gauge|guage|coat|coats|layer|layers|set|sets|nos|no|times|inch|inches|dia|diameter|thick|ply|micron|microns|bar|bars)\\b.*")) {
                return false;
            }
            try {
                if (Long.parseLong(cleanCode) > 999) {
                    return false;
                }
            } catch (Exception ignored) {}
            return true;
        }
        if (cleanCode.matches("^[B-Zb-z]$")) {
            return true;
        }
        if (cleanCode.equalsIgnoreCase("A")) {
            boolean startsWithCapital = restDesc.matches("^[A-Z].*");
            return hasData || startsWithCapital;
        }
        return false;
    }

    private final String configuredTessdataPath;
    private final String language;
    private volatile Path bundledTessdataPath;

    public JavaOcrTableService(
            @Value("${ocr.tessdata.path:}") String tessdataPath,
            @Value("${ocr.tessdata.language:eng}") String language) {
        this.configuredTessdataPath = tessdataPath;
        this.language = language;
    }

    public List<List<List<String>>> extractTableFromImage(BufferedImage image) throws Exception {
        Path tessdataPath = resolveTessdataPath();
        Tesseract tesseract = new Tesseract();
        tesseract.setDatapath(tessdataPath.toString());
        tesseract.setLanguage(language);
        List<Word> recognizedWords = tesseract.getWords(image, ITessAPI.TessPageIteratorLevel.RIL_WORD);

        List<OcrWord> words = recognizedWords.stream()
                .filter(word -> word.getText() != null && !word.getText().isBlank())
                .map(word -> new OcrWord(word.getText().trim(), word.getBoundingBox()))
                .toList();
        List<List<String>> table = toBoqRows(words, image.getWidth(), image.getHeight());
        return table.size() > 1 ? List.of(table) : List.of();
    }

    private Path resolveTessdataPath() throws IOException {
        if (configuredTessdataPath != null && !configuredTessdataPath.isBlank()) {
            Path configuredPath = Path.of(configuredTessdataPath).toAbsolutePath().normalize();
            if (!Files.isRegularFile(configuredPath.resolve(language + ".traineddata"))) {
                throw new IllegalStateException("Tesseract language data was not found at "
                        + configuredPath.resolve(language + ".traineddata")
                        + ". Configure ocr.tessdata.path to a tessdata directory containing the selected language.");
            }
            return configuredPath;
        }

        Path cachedPath = bundledTessdataPath;
        if (cachedPath != null) {
            return cachedPath;
        }
        synchronized (this) {
            if (bundledTessdataPath != null) {
                return bundledTessdataPath;
            }
            String modelName = language + ".traineddata";
            try (InputStream model = JavaOcrTableService.class.getResourceAsStream("/tessdata/" + modelName)) {
                if (model == null) {
                    throw new IllegalStateException("Tesseract language data " + modelName
                            + " is not bundled. Configure ocr.tessdata.path to a tessdata directory containing it.");
                }
                Path tempPath = Files.createTempDirectory("tactive-tessdata-");
                tempPath.toFile().deleteOnExit();
                Path languageData = tempPath.resolve(modelName);
                Files.copy(model, languageData);
                languageData.toFile().deleteOnExit();
                bundledTessdataPath = tempPath;
                return tempPath;
            }
        }
    }

    List<List<String>> toBoqRows(List<OcrWord> words, int imageWidth, int imageHeight) {
        List<WordLine> lines = groupLines(words, imageHeight);
        WordLine headerLine = findHeaderLine(lines, imageWidth, imageHeight);
        if (headerLine == null) {
            return List.of();
        }

        List<OcrWord> headerWords = new ArrayList<>(headerLine.words);
        double headerBand = Math.max(16.0, imageHeight * 0.025);
        for (WordLine line : lines) {
            if (line != headerLine
                    && Math.abs(line.centerY() - headerLine.centerY()) <= headerBand
                    && isHeaderContinuation(line)) {
                headerWords.addAll(line.words);
            }
        }
        ColumnLayout layout = columnLayout(headerWords, imageWidth, lines, headerLine);
        double[] boundaries = layout.boundaries;
        int columnCount = boundaries.length + 1;
        int descriptionColumn = layout.descriptionColumn;
        List<List<String>> rows = new ArrayList<>();
        rows.add(extractHeaderCells(headerWords, boundaries, columnCount));

        boolean headerAtTop = headerLine.centerY() < imageHeight / 2.0;
        WordLine previousDataLine = null;
        for (WordLine line : lines) {
            boolean inHeaderBand = line != headerLine
                    && Math.abs(line.centerY() - headerLine.centerY()) <= headerBand
                    && isHeaderContinuation(line);
            if (line == headerLine || (headerAtTop && line.centerY() <= headerLine.centerY())
                    || (!headerAtTop && line.centerY() >= headerLine.centerY())
                    || inHeaderBand
                    || isPageHeaderOrFooter(line)) {
                continue;
            }

            List<String> row = emptyCells(columnCount);
            for (OcrWord word : line.words) {
                int column = columnFor(word.centerX(), boundaries);
                row.set(column, append(row.get(column), word.text));
            }
            if (row.stream().allMatch(String::isBlank) || isDashOnly(row) || isPageFurnitureRow(row)) {
                continue;
            }
            if (descriptionColumn == 1 && columnCount >= 6) {
                separateEmbeddedCode(row);
            }
            boolean alignedSerialContinuation = descriptionColumn > 0
                    && !row.get(descriptionColumn).isBlank()
                    && !row.get(0).isBlank()
                    && rows.size() > 1
                    && rows.get(rows.size() - 1).get(0).isBlank()
                    && startsAtSameDescriptionColumn(previousDataLine, line, boundaries, imageWidth, descriptionColumn);
            if (isDescriptionContinuation(row, rows, previousDataLine, line, descriptionColumn)
                    && isCloseWrappedLine(previousDataLine, line, alignedSerialContinuation)) {
                int previousIndex = rows.size() - 1;
                List<String> previous = new ArrayList<>(rows.get(previousIndex));
                for (int column = 0; column < row.size(); column++) {
                    if (row.get(column).isBlank()) {
                        continue;
                    }
                    if (previous.get(column).isBlank()) {
                        previous.set(column, row.get(column));
                    } else if (!previous.get(column).equals(row.get(column)) && column == descriptionColumn) {
                        previous.set(column, append(previous.get(column), row.get(column)));
                    }
                }
                rows.set(previousIndex, previous);
            } else if (descriptionColumn == 1 && columnCount >= 6
                    && !row.get(0).isBlank() && rows.size() > 1) {
                List<String> lastRow = rows.get(rows.size() - 1);
                boolean lastHasNoCode = lastRow.get(0).isBlank();
                boolean lastHasNoData = lastRow.subList(2, lastRow.size()).stream().allMatch(String::isBlank);
                if (lastHasNoCode && lastHasNoData && !lastRow.get(1).isBlank() && !isHeadingTitle(lastRow.get(1).trim())) {
                    row.set(1, lastRow.get(1).trim() + " " + row.get(1));
                    rows.remove(rows.size() - 1);
                }
                rows.add(row);
            } else {
                rows.add(row);
            }
            previousDataLine = line;
        }
        return rows;
    }

    private void separateEmbeddedCode(List<String> row) {
        if (row.get(0).isBlank() && !row.get(1).isBlank()) {
            java.util.regex.Matcher m = CODE_IN_DESC.matcher(row.get(1));
            if (m.matches()) {
                String possibleCode = m.group(1);
                String restDesc = m.group(2).trim();
                if (isValidExtractedCode(possibleCode, restDesc, row.get(3), row.get(2), row.get(4))) {
                    row.set(0, possibleCode.toUpperCase(Locale.ROOT));
                    row.set(1, restDesc);
                }
            } else if (!row.get(3).isBlank() || !row.get(2).isBlank() || !row.get(4).isBlank()) {
                java.util.regex.Matcher endMatcher = Pattern.compile("^(.*?)\\s+([B-Zb-z])$").matcher(row.get(1));
                if (endMatcher.matches()) {
                    row.set(0, endMatcher.group(2).toUpperCase(Locale.ROOT));
                    row.set(1, endMatcher.group(1).trim());
                }
            }
        } else if (!row.get(0).isBlank() && !row.get(1).isBlank()) {
            if (!isValidExtractedCode(row.get(0), row.get(1), row.get(3), row.get(2), row.get(4))) {
                row.set(1, row.get(0) + " " + row.get(1));
                row.set(0, "");
            }
        }
    }

    private boolean isCloseWrappedLine(
            WordLine previousLine, WordLine currentLine, boolean alignedSerialContinuation) {
        if (previousLine == null || currentLine == null) {
            return false;
        }
        double lineHeight = Math.max(previousLine.height(), currentLine.height());
        double maxGap = alignedSerialContinuation
                ? Math.max(24.0, lineHeight * 2.5)
                : Math.max(24.0, lineHeight * 2.2);
        return currentLine.centerY() - previousLine.centerY()
                < maxGap;
    }

    private List<WordLine> groupLines(List<OcrWord> words, int imageHeight) {
        List<OcrWord> ordered = words.stream()
                .sorted(Comparator.comparingDouble(OcrWord::centerY).thenComparingDouble(OcrWord::centerX))
                .toList();
        List<WordLine> lines = new ArrayList<>();
        for (OcrWord word : ordered) {
            WordLine line = lines.stream()
                    .filter(candidate -> Math.abs(candidate.centerY() - word.centerY())
                            <= Math.max(5.0, Math.min(word.box.height * 1.6, imageHeight * 0.015)))
                    .min(Comparator.comparingDouble(candidate ->
                            Math.abs(candidate.centerY() - word.centerY())))
                    .orElse(null);
            if (line == null) {
                line = new WordLine();
                lines.add(line);
            }
            line.add(word);
        }
        lines.sort(Comparator.comparingDouble(WordLine::centerY));
        return lines;
    }

    private static final List<String> OCR_HEADER_KEYWORDS = List.of(
            "description", "desc", "item", "particular", "scope", "work",
            "qty", "quantity", "unit", "uom", "rate", "price", "amount",
            "total", "cost", "code", "no", "sno", "srno"
    );

    private boolean isBoqHeader(WordLine line) {
        String text = normalized(line.text());
        int count = 0;
        for (String kw : OCR_HEADER_KEYWORDS) {
            if (text.contains(kw)) {
                count++;
            }
        }
        return count >= 2 || (count >= 1 && line.words.size() >= 3);
    }

    private WordLine findHeaderLine(List<WordLine> lines, int imageWidth, int imageHeight) {
        for (WordLine line : lines) {
            if (line.centerY() > imageHeight * 0.5) {
                break;
            }
            if (isPageHeaderOrFooter(line)) {
                continue;
            }
            if (line.words.size() >= 3 && span(line) >= imageWidth * 0.50 && hasLargeGap(line)) {
                return line;
            }
        }
        WordLine keywordHeader = lines.stream().filter(this::isBoqHeader).findFirst().orElse(null);
        if (keywordHeader != null) {
            return keywordHeader;
        }
        return lines.stream()
                .filter(line -> line.centerY() < imageHeight * 0.45
                        && line.words.size() >= 3
                        && !isPageHeaderOrFooter(line))
                .findFirst()
                .orElse(null);
    }

    private ColumnLayout columnLayout(
            List<OcrWord> headerWords,
            int imageWidth,
            List<WordLine> lines,
            WordLine headerLine) {
        List<OcrWord> sorted = headerWords.stream()
                .sorted(Comparator.comparingDouble(word -> word.box.getMinX()))
                .toList();
        List<List<OcrWord>> clusters = new ArrayList<>();
        double joinGap = Math.max(8.0, imageWidth * 0.015);
        for (OcrWord word : sorted) {
            if (clusters.isEmpty()) {
                clusters.add(new ArrayList<>(List.of(word)));
                continue;
            }
            List<OcrWord> current = clusters.get(clusters.size() - 1);
            double lastRight = current.stream().mapToDouble(item -> item.box.getMaxX()).max().orElse(0);
            if (word.box.getMinX() - lastRight <= joinGap) {
                current.add(word);
            } else {
                clusters.add(new ArrayList<>(List.of(word)));
            }
        }
        if (clusters.size() < 2) {
            return new ColumnLayout(new double[]{imageWidth * 0.2}, 0);
        }

        double[] boundaries = new double[clusters.size() - 1];
        int descriptionColumn = 0;
        double widest = -1;
        for (int i = 0; i < clusters.size(); i++) {
            double width = clusterRight(clusters.get(i)) - clusterLeft(clusters.get(i));
            if (width > widest) {
                widest = width;
                descriptionColumn = i;
            }
        }
        for (int i = 0; i < boundaries.length; i++) {
            double leftRight = clusterRight(clusters.get(i));
            double rightLeft = clusterLeft(clusters.get(i + 1));
            double boundary = Math.max(leftRight + 2, rightLeft - Math.max(4, imageWidth * 0.008));
            if (i == descriptionColumn - 1) {
                double phraseStart = earliestPhraseStart(lines, headerLine, leftRight, rightLeft);
                if (phraseStart > leftRight) {
                    boundary = Math.max(leftRight + 2, Math.min(boundary, phraseStart - 1));
                }
            }
            if (i > 0) {
                boundary = Math.max(boundary, boundaries[i - 1] + 1);
            }
            boundaries[i] = boundary;
        }
        return new ColumnLayout(boundaries, descriptionColumn);
    }

    private double earliestPhraseStart(
            List<WordLine> lines, WordLine headerLine, double leftRight, double rightLeft) {
        double start = -1;
        for (WordLine line : lines) {
            if (line == headerLine || Math.abs(line.centerY() - headerLine.centerY()) <= 18) {
                continue;
            }
            List<OcrWord> words = line.words.stream()
                    .sorted(Comparator.comparingDouble(word -> word.box.getMinX()))
                    .toList();
            for (int i = 0; i < words.size() - 1; i++) {
                OcrWord word = words.get(i);
                OcrWord next = words.get(i + 1);
                double wordStart = word.box.getMinX();
                if (wordStart <= leftRight + 3 || wordStart >= rightLeft - 4) {
                    continue;
                }
                if (next.box.getMinX() - word.box.getMaxX() <= 14) {
                    start = start < 0 ? wordStart : Math.min(start, wordStart);
                }
            }
        }
        return start;
    }

    private double clusterLeft(List<OcrWord> cluster) {
        return cluster.stream().mapToDouble(word -> word.box.getMinX()).min().orElse(0);
    }

    private double clusterRight(List<OcrWord> cluster) {
        return cluster.stream().mapToDouble(word -> word.box.getMaxX()).max().orElse(0);
    }

    private boolean isHeaderContinuation(WordLine line) {
        if (isPageHeaderOrFooter(line) || line.words.size() > 8) {
            return false;
        }
        for (OcrWord word : line.words) {
            if (word.text.matches(".*\\d.*")) {
                return false;
            }
        }
        return true;
    }

    private double span(WordLine line) {
        return line.words.stream().mapToDouble(word -> word.box.getMaxX()).max().orElse(0)
                - line.words.stream().mapToDouble(word -> word.box.getMinX()).min().orElse(0);
    }

    private boolean hasLargeGap(WordLine line) {
        List<OcrWord> words = line.words.stream()
                .sorted(Comparator.comparingDouble(word -> word.box.getMinX()))
                .toList();
        for (int i = 1; i < words.size(); i++) {
            if (words.get(i).box.getMinX() - words.get(i - 1).box.getMaxX() > 25) {
                return true;
            }
        }
        return false;
    }

    private List<String> extractHeaderCells(List<OcrWord> headerWords, double[] boundaries, int columnCount) {
        List<String> headers = emptyCells(columnCount);
        List<OcrWord> ordered = headerWords.stream()
                .sorted(Comparator.comparingDouble(word -> word.box.getMinX()))
                .toList();
        for (OcrWord word : ordered) {
            int column = columnFor(word.centerX(), boundaries);
            headers.set(column, append(headers.get(column), word.text));
        }
        return headers;
    }

    private int columnFor(double centerX, double[] boundaries) {
        for (int i = 0; i < boundaries.length; i++) {
            if (centerX < boundaries[i]) {
                return i;
            }
        }
        return boundaries.length;
    }

    private boolean isPageHeaderOrFooter(WordLine line) {
        return isFurnitureText(normalized(line.text()));
    }

    private boolean isPageFurnitureRow(List<String> row) {
        return isFurnitureText(normalized(String.join(" ", row)));
    }

    private boolean isFurnitureText(String text) {
        if (text.isBlank()) {
            return false;
        }
        return text.startsWith("project")
                || text.startsWith("location")
                || text.startsWith("client")
                || text.startsWith("billno")
                || text.contains("totalcarriedtocollection")
                || text.contains("carriedtosummary")
                || text.contains("carriedtogransummary")
                || text.contains("grandsummary")
                || text.matches(".*page\\d+of\\d+.*")
                || text.matches("\\d+of\\d+")
                || text.matches("\\d+of\\d+.*");
    }

    private boolean isDashOnly(List<String> row) {
        boolean any = false;
        for (String cell : row) {
            if (cell == null || cell.isBlank()) {
                continue;
            }
            any = true;
            if (!cell.trim().matches("[-–—]+")) {
                return false;
            }
        }
        return any;
    }

    private static boolean isHeadingTitle(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.trim();
        String[] words = trimmed.split("\\s+");
        if (words.length > 5) {
            return false;
        }
        if (trimmed.endsWith(".") || trimmed.endsWith(":") || trimmed.endsWith(",")) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("the ") || lower.startsWith("allow ") || lower.startsWith("provide ")
                || lower.startsWith("to ") || lower.startsWith("for ")) {
            return false;
        }
        return true;
    }

    private boolean isDescriptionContinuation(
            List<String> row,
            List<List<String>> rows,
            WordLine previousLine,
            WordLine currentLine,
            int descriptionColumn) {
        if (rows.size() <= 1 || descriptionColumn < 0 || descriptionColumn >= row.size()) {
            return false;
        }
        List<String> previous = rows.get(rows.size() - 1);
        if (previous.equals(rows.get(0)) || previous.get(descriptionColumn).isBlank()) {
            return false;
        }
        String continued = row.get(descriptionColumn).trim();
        boolean lowerCaseWrap = !continued.isEmpty() && Character.isLowerCase(continued.charAt(0));
        if (isHeadingTitle(previous.get(descriptionColumn)) && !lowerCaseWrap) {
            return false;
        }
        for (int column = 0; column < descriptionColumn; column++) {
            if (!row.get(column).isBlank()) {
                return false;
            }
        }
        if (row.get(descriptionColumn).isBlank()) {
            boolean fillsEmptyCell = false;
            for (int column = 0; column < row.size(); column++) {
                if (column == descriptionColumn || row.get(column).isBlank()) {
                    continue;
                }
                if (!previous.get(column).isBlank() && !row.get(column).equals(previous.get(column))) {
                    return false;
                }
                fillsEmptyCell = true;
            }
            return fillsEmptyCell;
        }
        double gap = (previousLine != null && currentLine != null)
                ? (currentLine.centerY() - previousLine.centerY()) : 0;
        double lineHeight = (previousLine != null && currentLine != null)
                ? Math.max(previousLine.height(), currentLine.height()) : 12;
        if (gap > Math.max(22.0, lineHeight * 2.2)) {
            return false;
        }
        for (int column = descriptionColumn + 1; column < row.size(); column++) {
            if (!row.get(column).isBlank()
                    && !previous.get(column).isBlank()
                    && !row.get(column).equals(previous.get(column))) {
                return false;
            }
        }
        return true;
    }

    private boolean startsAtSameDescriptionColumn(
            WordLine previousLine,
            WordLine currentLine,
            double[] boundaries,
            int imageWidth,
            int descriptionColumn) {
        if (previousLine == null || currentLine == null) {
            return false;
        }
        double previousStart = descriptionStartX(previousLine, boundaries, descriptionColumn);
        double currentStart = descriptionStartX(currentLine, boundaries, descriptionColumn);
        return previousStart >= 0
                && currentStart >= 0
                && Math.abs(previousStart - currentStart) <= Math.max(3, imageWidth * 0.01);
    }

    private double descriptionStartX(WordLine line, double[] boundaries, int descriptionColumn) {
        return line.words.stream()
                .filter(word -> columnFor(word.centerX(), boundaries) == descriptionColumn)
                .mapToDouble(word -> word.box.getMinX())
                .min()
                .orElse(-1);
    }

    private List<String> emptyCells(int columnCount) {
        List<String> cells = new ArrayList<>();
        for (int i = 0; i < columnCount; i++) {
            cells.add("");
        }
        return cells;
    }

    private static final class ColumnLayout {
        private final double[] boundaries;
        private final int descriptionColumn;

        private ColumnLayout(double[] boundaries, int descriptionColumn) {
            this.boundaries = boundaries;
            this.descriptionColumn = descriptionColumn;
        }
    }

    private String append(String existing, String value) {
        return existing.isBlank() ? value : existing + " " + value;
    }

    private String normalized(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    record OcrWord(String text, Rectangle box) {
        double centerX() {
            return box.getCenterX();
        }

        double centerY() {
            return box.getCenterY();
        }
    }

    private static final class WordLine {
        private final List<OcrWord> words = new ArrayList<>();

        private void add(OcrWord word) {
            words.add(word);
        }

        private double height() {
            return words.stream().mapToDouble(word -> word.box.getHeight()).max().orElse(0);
        }

        private double centerY() {
            return words.stream().mapToDouble(OcrWord::centerY).average().orElse(0);
        }

        private String text() {
            return words.stream().sorted(Comparator.comparingDouble(OcrWord::centerX))
                    .map(OcrWord::text).reduce((left, right) -> left + " " + right).orElse("");
        }
    }
}

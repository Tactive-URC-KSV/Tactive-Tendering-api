package com.ksv.tactive.fileservice;

import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;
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
import java.util.Collections;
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

    List<List<List<String>>> extractTableFromImage(BufferedImage image, TableLayout layout, int pageNumber)
            throws Exception {
        Tesseract tesseract = createTesseract();
        for (OcrTableGrid grid : OcrTableGrid.findCandidates(image)) {
            List<String> headers = readGridHeaders(tesseract, image, grid);
            if (PdfFileService.isStructuredBoqHeader(headers)) {
                layout.remember(grid, headers, image.getWidth(), pageNumber);
                return List.of(readGridRows(tesseract, image, grid, headers));
            }
        }

        OcrTableGrid continuation = layout.continuation(image, pageNumber);
        if (continuation != null) {
            layout.remember(continuation, layout.headers, image.getWidth(), pageNumber);
            return List.of(readGridRows(tesseract, image, continuation, layout.headers));
        }
        List<List<String>> table = toBoqRows(recognizeWords(tesseract, image), image.getWidth(), image.getHeight());
        return table.size() > 1 ? List.of(table) : List.of();
    }

    private Tesseract createTesseract() throws IOException {
        Tesseract tesseract = new Tesseract();
        tesseract.setDatapath(resolveTessdataPath().toString());
        tesseract.setLanguage(language);
        return tesseract;
    }

    private List<OcrWord> recognizeWords(Tesseract tesseract, BufferedImage image) {
        List<Word> recognizedWords = tesseract.getWords(image, ITessAPI.TessPageIteratorLevel.RIL_WORD);
        return recognizedWords.stream()
                .filter(word -> word.getText() != null && !word.getText().isBlank())
                .map(word -> new OcrWord(word.getText().trim(), word.getBoundingBox()))
                .toList();
    }

    List<List<String>> readPositionedGrid(BufferedImage image, List<OcrWord> words,
                                          double pageWidth, double pageHeight, TableLayout layout, int pageNumber) {
        double scaleX = image.getWidth() / pageWidth;
        double scaleY = image.getHeight() / pageHeight;
        List<OcrWord> scaledWords = words.stream()
                .map(word -> new OcrWord(word.text, new Rectangle(
                        (int) Math.round(word.box.x * scaleX), (int) Math.round(word.box.y * scaleY),
                        (int) Math.round(word.box.width * scaleX), (int) Math.round(word.box.height * scaleY))))
                .toList();

        for (OcrTableGrid grid : OcrTableGrid.findCandidates(image)) {
            List<String> headers = readPositionedRow(scaledWords, grid.edges(), grid.top(), grid.headerBottom(),
                    image.getHeight());
            if (PdfFileService.isStructuredBoqHeader(headers)) {
                layout.remember(grid, headers, image.getWidth(), pageNumber);
                return readPositionedBody(image, scaledWords, grid, headers);
            }
        }
        OcrTableGrid grid = layout.continuation(image, pageNumber);
        if (grid == null) return List.of();
        layout.remember(grid, layout.headers, image.getWidth(), pageNumber);
        return readPositionedBody(image, scaledWords, grid, layout.headers);
    }

    private List<List<String>> readPositionedBody(BufferedImage image, List<OcrWord> words,
                                                  OcrTableGrid grid, List<String> headers) {
        List<List<String>> rows = new ArrayList<>();
        rows.add(headers);
        List<Integer> rowEdges = grid.rowEdges(image);
        List<Rectangle> codeCells = new ArrayList<>();
        List<String> fields = headers.stream().map(PdfFileService::boqHeaderField).toList();
        int codeColumn = fields.indexOf("code");
        int quantityColumn = fields.indexOf("quantity");
        for (int i = 0; i + 1 < rowEdges.size(); i++) {
            int top = rowEdges.get(i);
            if (top < grid.headerBottom()) continue;
            int bottom = rowEdges.get(i + 1);
            List<String> row = readPositionedRow(words, grid.edges(), top, bottom, image.getHeight());
            if (row.stream().allMatch(String::isBlank)) continue;
            rows.add(new ArrayList<>(row));
            if (codeColumn >= 0 && quantityColumn >= 0 && !row.get(quantityColumn).isBlank()) {
                int left = grid.edges().get(codeColumn);
                int right = grid.edges().get(codeColumn + 1);
                codeCells.add(new Rectangle(left, top, right - left, bottom - top));
            } else {
                codeCells.add(null);
            }
        }
        recoverCodeSeparators(image, rows, codeCells, codeColumn);
        return rows;
    }

    private void recoverCodeSeparators(BufferedImage image, List<List<String>> rows, List<Rectangle> cells,
                                       int codeColumn) {
        if (codeColumn < 0) return;
        int expectedSeparators = 0;
        for (int i = 0; i < cells.size(); i++) {
            String code = rows.get(i + 1).get(codeColumn);
            if (cells.get(i) != null && code.matches("\\d+(?:\\.\\d+)+")) {
                expectedSeparators = Math.max(expectedSeparators, (int) code.chars().filter(c -> c == '.').count());
            }
        }
        if (expectedSeparators < 2) return;
        Tesseract tesseract = null;
        for (int i = 0; i < cells.size(); i++) {
            Rectangle cell = cells.get(i);
            List<String> row = rows.get(i + 1);
            String code = row.get(codeColumn);
            if (cell == null || cell.width <= 14 || cell.height <= 14 || !code.matches("\\d+(?:\\.\\d+)*")
                    || code.chars().filter(c -> c == '.').count() >= expectedSeparators) continue;
            try {
                if (tesseract == null) {
                    tesseract = createTesseract();
                    tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_SINGLE_LINE);
                }
                String recognized = tesseract.doOCR(image.getSubimage(cell.x + 7, cell.y + 7,
                        cell.width - 14, cell.height - 14)).strip();
                if (recognized.matches("\\d+(?:\\.\\d+)+")
                        && recognized.chars().filter(c -> c == '.').count() > code.chars().filter(c -> c == '.').count()
                        && recognized.replace(".", "").equals(code.replace(".", ""))) {
                    row.set(codeColumn, recognized);
                }
            } catch (IOException | IllegalStateException | LinkageError unavailable) {
                return;
            } catch (TesseractException unreadableCell) {
                // Keep the embedded value if OCR cannot read this cell.
            }
        }
    }

    private List<String> readPositionedRow(List<OcrWord> words, List<Integer> edges, int top, int bottom,
                                            int imageHeight) {
        List<List<OcrWord>> columns = new ArrayList<>();
        for (int i = 1; i < edges.size(); i++) columns.add(new ArrayList<>());
        for (OcrWord word : words) {
            if (word.centerY() < top || word.centerY() >= bottom) continue;
            for (int column = 0; column < columns.size(); column++) {
                if (word.centerX() >= edges.get(column) && word.centerX() < edges.get(column + 1)) {
                    columns.get(column).add(word);
                    break;
                }
            }
        }
        return columns.stream()
                .map(column -> String.join(" ", groupLines(column, imageHeight, true).stream()
                        .map(WordLine::text).toList()))
                .toList();
    }

    private List<String> readGridHeaders(Tesseract tesseract, BufferedImage image, OcrTableGrid grid)
            throws Exception {
        List<Integer> edges = grid.edges();
        int last = edges.size() - 1;
        int[] starts = new int[edges.size()];
        starts[0] = starts[last] = grid.top();
        for (int i = 1; i < last; i++) {
            starts[i] = grid.dividerStart(image, edges.get(i));
        }
        List<String> headers = new ArrayList<>();
        tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_SINGLE_BLOCK);
        try {
            for (int left = 0; left < last; ) {
                int right = left + 1;
                int splitY = starts[right];
                if (splitY > grid.top() + (grid.headerBottom() - grid.top()) / 5
                        && splitY < grid.headerBottom() - 8) {
                    while (right < last && Math.abs(starts[right] - splitY) <= 5) right++;
                    String parent = readHeaderCell(tesseract, image, edges.get(left), edges.get(right), grid.top(), splitY);
                    for (int i = left; i < right; i++) {
                        String child = readHeaderCell(tesseract, image, edges.get(i), edges.get(i + 1), splitY, grid.headerBottom());
                        headers.add(append(parent, child));
                    }
                } else {
                    headers.add(readHeaderCell(tesseract, image, edges.get(left), edges.get(right), grid.top(), grid.headerBottom()));
                }
                left = right;
            }
        } finally {
            tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_AUTO);
        }
        return headers;
    }

    private String readHeaderCell(Tesseract tesseract, BufferedImage image, int left, int right,
                                  int top, int bottom) throws Exception {
        int inset = 5;
        return tesseract.doOCR(image.getSubimage(left + inset, top + inset,
                        right - left - 2 * inset, bottom - top - 2 * inset))
                .replaceAll("\\s+", " ").strip();
    }

    private List<List<String>> readGridRows(Tesseract tesseract, BufferedImage image, OcrTableGrid grid,
                                            List<String> headers) throws Exception {
        List<Integer> edges = grid.edges();
        double[] boundaries = edges.subList(1, edges.size() - 1).stream().mapToDouble(Integer::doubleValue).toArray();
        List<OcrWord> body = new ArrayList<>();
        List<String> fields = headers.stream().map(PdfFileService::boqHeaderField).toList();
        int top = grid.headerBottom() + 5;
        int height = grid.bottom() - top - 5;
        for (int column = 0; column < headers.size(); column++) {
            int left = edges.get(column) + 5;
            int width = edges.get(column + 1) - left - 5;
            BufferedImage columnImage = image.getSubimage(left, top, width, height);
            String field = fields.get(column);
            if (field.equals("code") || field.equals("quantity")) {
                readIsolatedLines(tesseract, columnImage, left, top, body);
                continue;
            }
            tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_SINGLE_COLUMN);
            for (OcrWord word : recognizeWords(tesseract, columnImage)) {
                if (word.text.matches("[-–—|]+")) continue;
                Rectangle pageBox = new Rectangle(word.box);
                pageBox.translate(left, top);
                body.add(new OcrWord(word.text, pageBox));
            }
        }
        List<List<String>> rows = new ArrayList<>();
        rows.add(headers);
        List<WordLine> lines = groupLines(body, image.getHeight(), true);
        int codeColumn = fields.indexOf("code");
        int descriptionColumn = fields.indexOf("description");
        WordLine previousLine = null;
        boolean pendingDescription = false;
        for (WordLine line : lines) {
            if (isPageHeaderOrFooter(line)) continue;
            List<String> row = new ArrayList<>(Collections.nCopies(headers.size(), ""));
            line.words.stream().sorted(Comparator.comparingDouble(OcrWord::centerX)).forEach(word -> {
                int column = columnFor(word.centerX(), boundaries);
                row.set(column, append(row.get(column), word.text));
            });
            boolean nearPrevious = previousLine != null
                    && line.centerY() - previousLine.centerY() <= Math.max(line.height(), previousLine.height()) * 1.1;
            if (nearPrevious && codeColumn >= 0 && descriptionColumn >= 0) {
                List<String> previous = rows.getLast();
                if (!row.get(codeColumn).isBlank() && row.get(descriptionColumn).isBlank()
                        && isDescriptionOnly(previous, descriptionColumn)) {
                    row.set(descriptionColumn, previous.get(descriptionColumn));
                    rows.removeLast();
                    pendingDescription = true;
                } else if (!previous.get(codeColumn).isBlank() && isDescriptionOnly(row, descriptionColumn)
                        && (pendingDescription || row.get(descriptionColumn).startsWith("("))) {
                    previous.set(descriptionColumn, append(previous.get(descriptionColumn), row.get(descriptionColumn)));
                    previousLine = line;
                    continue;
                } else {
                    pendingDescription = false;
                }
            } else {
                pendingDescription = false;
            }
            rows.add(row);
            previousLine = line;
        }
        return rows;
    }

    private boolean isDescriptionOnly(List<String> row, int descriptionColumn) {
        String description = row.get(descriptionColumn);
        return !description.isBlank() && (description.startsWith("(") || !isHeadingTitle(description))
                && row.stream().filter(value -> !value.isBlank()).count() == 1;
    }

    private void readIsolatedLines(Tesseract tesseract, BufferedImage column, int left, int top,
                                   List<OcrWord> body) throws Exception {
        tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_SINGLE_LINE);
        int start = -1;
        int lastInk = -1;
        int width = column.getWidth();
        for (int y = 0; y <= column.getHeight() + 3; y++) {
            int darkPixels = 0;
            if (y < column.getHeight()) {
                for (int x = 0; x < width; x++) {
                    if ((column.getRGB(x, y) & 0xff) < 128) darkPixels++;
                }
            }
            if (darkPixels >= 2 && darkPixels < width * 0.7) {
                if (start < 0) start = y;
                lastInk = y;
            } else if (start >= 0 && y - lastInk > 3) {
                if (lastInk - start >= 4) {
                    int from = Math.max(0, start - 3);
                    int to = Math.min(column.getHeight(), lastInk + 4);
                    String text = tesseract.doOCR(column.getSubimage(0, from, width, to - from)).strip();
                    if (!text.isBlank()) {
                        body.add(new OcrWord(text, new Rectangle(left, top + start, width, lastInk - start + 1)));
                    }
                }
                start = -1;
            }
        }
    }

    static final class TableLayout {
        private List<Integer> edges = List.of();
        private List<String> headers = List.of();
        private int width;
        private int pageNumber;

        void remember(OcrTableGrid grid, List<String> headers, int width, int pageNumber) {
            this.edges = grid.edges();
            this.headers = headers;
            this.width = width;
            this.pageNumber = pageNumber;
        }

        OcrTableGrid continuation(BufferedImage image, int nextPage) {
            if (edges.isEmpty() || nextPage != pageNumber + 1) return null;
            return OcrTableGrid.continuation(image, edges, width);
        }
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
        return groupLines(words, imageHeight, false);
    }

    private List<WordLine> groupLines(List<OcrWord> words, int imageHeight, boolean gridAligned) {
        List<OcrWord> ordered = words.stream()
                .sorted(Comparator.comparingDouble(OcrWord::centerY).thenComparingDouble(OcrWord::centerX))
                .toList();
        List<WordLine> lines = new ArrayList<>();
        for (OcrWord word : ordered) {
            WordLine line = lines.stream()
                    .filter(candidate -> Math.abs(candidate.centerY() - word.centerY())
                            <= Math.max(5.0, Math.min(word.box.height * (gridAligned ? 0.52 : 1.6), imageHeight * 0.015)))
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

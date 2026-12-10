package com.ksv.tactive.fileservice;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.springframework.stereotype.Service;
import technology.tabula.Page;
import technology.tabula.Table;
import technology.tabula.extractors.BasicExtractionAlgorithm;
import technology.tabula.extractors.SpreadsheetExtractionAlgorithm;

import java.util.ArrayList;
import java.util.List;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;

@Service
public class HybridPdfExtractionEngine {

    private final JavaOcrTableService javaOcrTableService;
    private final FormattedBoqPdfExtractor formattedBoqPdfExtractor;

    public HybridPdfExtractionEngine(
            JavaOcrTableService javaOcrTableService,
            FormattedBoqPdfExtractor formattedBoqPdfExtractor) {
        this.javaOcrTableService = javaOcrTableService;
        this.formattedBoqPdfExtractor = formattedBoqPdfExtractor;
    }

    /**
     * Validates that the PDF can be read and is not password protected.
     */
    public void validatePdfDocument(PDDocument document) {
        if (document.isEncrypted()) {
            throw new IllegalArgumentException("Password-protected PDFs are not supported.");
        }
        
        if (document.getNumberOfPages() == 0) {
            throw new IllegalArgumentException("The PDF contains no pages.");
        }
    }

    /**
     * Extracts table rows from a PDF page using a hybrid approach.
     * Uses Tabula for selectable text and Java OCR for scanned or poorly structured tables.
     * 
     * @param document The PDDocument.
     * @param page Tabula's Page object.
     * @param pageIndex 1-based index of the page in the document.
     * @return List of rows (each row is a List of Strings representing cells).
     */
    List<List<String>> extractTableRows(PDDocument document, Page page, int pageIndex,
                                       JavaOcrTableService.TableLayout layout) throws Exception {
        
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(pageIndex);
        stripper.setEndPage(pageIndex);
        String pageText = stripper.getText(document);
        
        List<List<String>> rows = new ArrayList<>();
        BufferedImage image = null;

        // If the page has sufficient text, try Tabula
        if (pageText != null && pageText.trim().length() >= 50) {
            List<List<String>> formattedRows = formattedBoqPdfExtractor.extractRows(document, pageIndex);
            if (formattedRows.size() > 1 && !PdfFileService.hasMergedBoqHeader(formattedRows.getFirst())) {
                return formattedRows;
            }

            List<JavaOcrTableService.OcrWord> positionedWords =
                    extractPositionedWords(document, pageIndex);
            var resources = document.getPage(pageIndex - 1).getResources();
            if (resources != null) {
                for (var name : resources.getXObjectNames()) {
                    if (!(resources.getXObject(name) instanceof PDImageXObject)) continue;
                    image = new PDFRenderer(document).renderImageWithDPI(pageIndex - 1, 300);
                    var gridRows = javaOcrTableService.readPositionedGrid(
                            image, positionedWords, page.getWidth(), page.getHeight(), layout, pageIndex);
                    if (!gridRows.isEmpty()) return gridRows;
                    break;
                }
            }
            List<List<String>> positionedRows = javaOcrTableService.toBoqRows(
                    positionedWords, (int) Math.round(page.getWidth()), (int) Math.round(page.getHeight()));
            if (positionedRows.size() > 1 && !PdfFileService.hasMergedBoqHeader(positionedRows.getFirst())) {
                return positionedRows;
            }

            // Try Tabula's SpreadsheetExtractionAlgorithm (for bordered tables)
            SpreadsheetExtractionAlgorithm sea = new SpreadsheetExtractionAlgorithm();
            List<Table> tables = sea.extract(page);
            
            if (hasValidTables(tables)) {
                rows = extractRowsFromTabula(tables);
            } else {
                // Fallback to Tabula's BasicExtractionAlgorithm (for borderless tables)
                BasicExtractionAlgorithm bea = new BasicExtractionAlgorithm();
                List<Table> basicTables = bea.extract(page);
                
                if (hasValidTables(basicTables)) {
                    rows = extractRowsFromTabula(basicTables);
                }
            }
        }

        if (rows.isEmpty() || !hasMinimumColumns(rows, 3) || PdfFileService.hasMergedBoqHeader(rows.getFirst())) {
            if (image == null) image = new PDFRenderer(document).renderImageWithDPI(pageIndex - 1, 300);
            List<List<List<String>>> ocrTables = javaOcrTableService.extractTableFromImage(image, layout, pageIndex);
            List<List<String>> ocrRows = new ArrayList<>();
            for (List<List<String>> ocrTable : ocrTables) {
                ocrRows.addAll(ocrTable);
            }
            if (!ocrRows.isEmpty()) {
                rows = ocrRows;
            }
        }

        return !rows.isEmpty() && PdfFileService.hasMergedBoqHeader(rows.getFirst()) ? List.of() : rows;
    }

    private List<JavaOcrTableService.OcrWord> extractPositionedWords(
            PDDocument document, int pageIndex) throws Exception {
        List<JavaOcrTableService.OcrWord> words = new ArrayList<>();
        PDFTextStripper positionedStripper = new PDFTextStripper() {
            @Override
            protected void writeString(String text, List<TextPosition> textPositions) {
                StringBuilder wordText = new StringBuilder();
                double left = 0;
                double top = 0;
                double right = 0;
                double bottom = 0;
                for (TextPosition position : textPositions) {
                    String character = position.getUnicode();
                    if (character == null || character.isBlank()) {
                        addPositionedWord(words, wordText, left, top, right, bottom);
                        wordText.setLength(0);
                        continue;
                    }

                    double x = position.getXDirAdj();
                    double y = position.getYDirAdj() - position.getHeightDir();
                    double characterRight = x + position.getWidthDirAdj();
                    double characterBottom = y + position.getHeightDir();
                    if (wordText.isEmpty()) {
                        left = x;
                        top = y;
                        right = characterRight;
                        bottom = characterBottom;
                    } else {
                        left = Math.min(left, x);
                        top = Math.min(top, y);
                        right = Math.max(right, characterRight);
                        bottom = Math.max(bottom, characterBottom);
                    }
                    wordText.append(character);
                }
                addPositionedWord(words, wordText, left, top, right, bottom);
            }
        };
        positionedStripper.setStartPage(pageIndex);
        positionedStripper.setEndPage(pageIndex);
        positionedStripper.getText(document);
        return words;
    }

    private void addPositionedWord(
            List<JavaOcrTableService.OcrWord> words,
            StringBuilder wordText,
            double left,
            double top,
            double right,
            double bottom) {
        if (wordText.isEmpty()) {
            return;
        }
        int x = (int) Math.floor(left);
        int y = (int) Math.floor(top);
        int width = Math.max(1, (int) Math.ceil(right) - x);
        int height = Math.max(1, (int) Math.ceil(bottom) - y);
        words.add(new JavaOcrTableService.OcrWord(
                wordText.toString(), new Rectangle(x, y, width, height)));
    }

    private boolean hasValidTables(List<Table> tables) {
        if (tables == null || tables.isEmpty()) {
            return false;
        }
        for (Table table : tables) {
            if (table.getRowCount() > 1 && table.getColCount() >= 2) {
                return true;
            }
        }
        return false;
    }

    private boolean hasMinimumColumns(List<List<String>> rows, int minColumns) {
        for (List<String> row : rows) {
            if (row.size() >= minColumns) {
                return true;
            }
        }
        return false;
    }

    private List<List<String>> extractRowsFromTabula(List<Table> tables) {
        List<List<String>> rows = new ArrayList<>();
        for (Table table : tables) {
            for (var tableRow : table.getRows()) {
                List<String> rawCells = tableRow.stream()
                        .map(cell -> cell.getText() != null ? cell.getText().trim() : "")
                        .toList();
                List<List<String>> splitRows = splitTabulaRowIfMultipleItems(rawCells);
                for (List<String> r : splitRows) {
                    rows.add(normalizeTabulaRow(r));
                }
            }
        }
        return rows;
    }

    private List<List<String>> splitTabulaRowIfMultipleItems(List<String> rawCells) {
        if (rawCells.size() < 2 || rawCells.get(1) == null) {
            return List.of(rawCells);
        }
        String descCell = rawCells.get(1);
        if (!descCell.contains("\n") && !descCell.contains("\r")) {
            return List.of(rawCells);
        }

        String[] descLines = descCell.split("\\r?\\n");
        java.util.regex.Pattern lineCodePattern = java.util.regex.Pattern.compile(
                "(?i)^([A-Za-z]|\\d+(?:\\.\\d+)*)[.)\\s]+([A-Za-z].*)$");

        List<Integer> itemLineIndices = new ArrayList<>();
        for (int i = 0; i < descLines.length; i++) {
            if (lineCodePattern.matcher(descLines[i].trim()).matches()) {
                itemLineIndices.add(i);
            }
        }

        if (itemLineIndices.size() < 2) {
            return List.of(rawCells);
        }

        List<List<String>> result = new ArrayList<>();
        int firstItemIndex = itemLineIndices.get(0);
        if (firstItemIndex > 0) {
            StringBuilder preamble = new StringBuilder();
            for (int i = 0; i < firstItemIndex; i++) {
                if (!preamble.isEmpty()) preamble.append(" ");
                preamble.append(descLines[i].trim());
            }
            List<String> preambleRow = new ArrayList<>(rawCells);
            preambleRow.set(0, "");
            preambleRow.set(1, preamble.toString());
            for (int c = 2; c < preambleRow.size(); c++) {
                preambleRow.set(c, "");
            }
            result.add(preambleRow);
        }

        String[] uomLines = rawCells.size() > 3 && rawCells.get(3) != null
                ? rawCells.get(3).split("\\r?\\n")
                : new String[0];
        String[] qtyLines = rawCells.size() > 2 && rawCells.get(2) != null
                ? rawCells.get(2).split("\\r?\\n")
                : new String[0];
        String[] rateLines = rawCells.size() > 4 && rawCells.get(4) != null
                ? rawCells.get(4).split("\\r?\\n")
                : new String[0];
        String[] amountLines = rawCells.size() > 5 && rawCells.get(5) != null
                ? rawCells.get(5).split("\\r?\\n")
                : new String[0];

        for (int k = 0; k < itemLineIndices.size(); k++) {
            int lineIdx = itemLineIndices.get(k);
            int nextLineIdx = (k + 1 < itemLineIndices.size()) ? itemLineIndices.get(k + 1) : descLines.length;
            StringBuilder itemDesc = new StringBuilder(descLines[lineIdx].trim());
            for (int j = lineIdx + 1; j < nextLineIdx; j++) {
                itemDesc.append(" ").append(descLines[j].trim());
            }

            java.util.regex.Matcher m = lineCodePattern.matcher(itemDesc.toString());
            String code = "";
            String cleanDesc = itemDesc.toString();
            if (m.matches()) {
                code = m.group(1).toUpperCase(java.util.Locale.ROOT);
                cleanDesc = m.group(2).trim();
            }

            List<String> subRow = new ArrayList<>(rawCells);
            subRow.set(0, code);
            subRow.set(1, cleanDesc);
            if (subRow.size() > 2) {
                subRow.set(2, k < qtyLines.length ? qtyLines[k].trim() : (qtyLines.length == 1 ? qtyLines[0].trim() : ""));
            }
            if (subRow.size() > 3) {
                subRow.set(3, k < uomLines.length ? uomLines[k].trim() : (uomLines.length == 1 ? uomLines[0].trim() : ""));
            }
            if (subRow.size() > 4) {
                subRow.set(4, k < rateLines.length ? rateLines[k].trim() : (rateLines.length == 1 ? rateLines[0].trim() : ""));
            }
            if (subRow.size() > 5) {
                subRow.set(5, k < amountLines.length ? amountLines[k].trim() : (amountLines.length == 1 ? amountLines[0].trim() : ""));
            }
            result.add(subRow);
        }

        return result;
    }

    static List<String> normalizeTabulaRow(List<String> cells) {
        return cells.stream()
                .map(cell -> cell == null ? "" : cell.replaceAll("\\s*\\R\\s*", " ").trim())
                .toList();
    }
}

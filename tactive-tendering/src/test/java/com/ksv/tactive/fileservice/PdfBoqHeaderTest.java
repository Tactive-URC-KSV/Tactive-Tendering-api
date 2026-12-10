package com.ksv.tactive.fileservice;

import com.ksv.tactive.dto.ExcelExtractBOQ;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PdfBoqHeaderTest {

    @Test
    void prefersColumnLabelsOverContractText() {
        List<String> paragraph = List.of("1 GENERAL",
                "Item rates and prices include quantity, unit cost and total amount.");
        List<String> headers = List.of("Item\nNo", "Description", "Unit", "Estimated\nQuantity",
                "Unit Rate In words R.O", "Unit Rate In Figures R.O", "Amount R.O");
        List<String> item = List.of("1.3.5(i)a", "Soil investigation and report", "LS", "1", "", "", "");

        assertFalse(PdfFileService.isStructuredBoqHeader(paragraph));
        assertEquals(List.of(headers, item),
                PdfFileService.rowsFromBoqHeader(List.of(paragraph, headers, item)));
    }

    @Test
    void usesTheImageDividerBetweenCodeAndActivityName() {
        var layout = new JavaOcrTableService.TableLayout();
        var service = new JavaOcrTableService("", "eng");
        var headerAndItem = List.of(word("Sl_No", 70, 91), word("Code", 360, 91),
                word("Activity", 397, 91), word("Name", 425, 91), word("UOM", 495, 91),
                word("BOQ Qty", 575, 91), word("4", 70, 150), word("16.1.1.1", 260, 150),
                word("PPR Pipe", 397, 150), word("LM", 495, 150), word("30", 575, 150));
        var rows = service.readPositionedGrid(tableImage(true, 650), headerAndItem, 900, 650, layout, 1);

        assertTrue(PdfFileService.hasMergedBoqHeader(List.of("Sl_No", "Code Activity Name", "UOM", "BOQ Qty")));
        assertEquals(List.of("Sl_No", "Code", "Activity Name", "UOM", "BOQ Qty", "", ""), rows.getFirst());
        assertEquals(List.of("4", "16.1.1.1", "PPR Pipe", "LM", "30", "", ""), rows.get(1));

        var continuation = service.readPositionedGrid(tableImage(false, 650), headerAndItem.subList(6, 11),
                900, 650, layout, 2);
        assertEquals(rows, continuation);
    }

    private JavaOcrTableService.OcrWord word(String text, int x, int y) {
        return new JavaOcrTableService.OcrWord(text, new Rectangle(x, y, 20, 10));
    }

    @Test
    void keepsCompoundItemNumbersInTheMappedCodeField() {
        ExcelExtractBOQ item = new ExcelExtractBOQ();
        item.setBoqCode("1.3.5(i)a");
        item.setBoqName("Soil investigation and report");
        PdfFileService.normalizePdfItemCodeAndDescription(item);
        assertEquals("1.3.5(i)a", item.getBoqCode());
        assertEquals("Soil investigation and report", item.getBoqName());

        item.setBoqCode("16.1.1.1");
        item.setBoqName("32mm PPR Pipe");
        PdfFileService.normalizePdfItemCodeAndDescription(item);
        assertEquals("16.1.1.1", item.getBoqCode());
        assertEquals("32mm PPR Pipe", item.getBoqName());
    }

    @Test
    void detectsAGroupedHeaderAndRecognizesTheGridOnTheNextPage() {
        OcrTableGrid grid = OcrTableGrid.findCandidates(tableImage(true, 650)).getFirst();
        assertEquals(List.of(50, 130, 390, 460, 550, 650, 740, 850), grid.edges());
        assertTrue(grid.dividerStart(tableImage(true, 650), 650) > grid.top() + 10);

        BufferedImage continuation = tableImage(false, 650);
        OcrTableGrid continuedGrid = OcrTableGrid.continuation(continuation, grid.edges(), continuation.getWidth());
        assertNotNull(continuedGrid);
        assertEquals(continuedGrid.top(), continuedGrid.headerBottom());
        assertNull(OcrTableGrid.continuation(tableImage(false, 680), grid.edges(), continuation.getWidth()));
    }

    private BufferedImage tableImage(boolean hasHeader, int rateDivider) {
        BufferedImage image = new BufferedImage(900, 650, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, 900, 650);
        graphics.setColor(Color.BLACK);
        graphics.drawLine(50, 80, 850, 80);
        graphics.drawLine(50, 550, 850, 550);
        if (hasHeader) {
            graphics.drawLine(50, 125, 850, 125);
            graphics.drawLine(550, 100, 740, 100);
        }
        for (int x : new int[]{50, 130, 390, 460, 550, rateDivider, 740, 850}) {
            graphics.drawLine(x, hasHeader && x == rateDivider ? 100 : 80, x, 550);
        }
        graphics.dispose();
        return image;
    }
}

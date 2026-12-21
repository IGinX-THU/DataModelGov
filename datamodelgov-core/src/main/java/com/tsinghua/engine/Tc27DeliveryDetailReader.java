package com.tsinghua.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * TC27 UQ 交付 Excel 的 Java POI 只读解析器(零 MATLAB 目标机)。
 *
 * 产出与 dmg_tc27_read.m 完全同构的明细 JSON:
 * <pre>
 * { parameterTable: [ { name, baseName, groupKind, c_index, coordinate,
 *     deterministicEstimate, lower_bound, upper_bound,
 *     posteriorMean, posteriorMedian, posteriorQ025, posteriorQ975, credibleWidth95 } ],
 *   delivery: { manifest: { schema_version: ..., ... } } }
 * </pre>
 * 数据源 sheet:
 * - ParameterDictionary: node_id / group_kind / c_index / coordinate / point_estimate / lower_bound / upper_bound
 * - PosteriorSamples:    weight + 每参数一列(列名=node_id);分位数/均值按 weight 归一后加权计算
 * - Manifest:            逐行键值写入 delivery.manifest
 *
 * 约束:只读 Excel + 写 detail JSON,不改 MATLAB 源码;POI 失败由调用方回退 MATLAB 适配器。
 */
public final class Tc27DeliveryDetailReader {
    private static final DataFormatter FMT = new DataFormatter();

    private Tc27DeliveryDetailReader() { }

    /** 是否 TC27 UQ 交付(ParameterDictionary 含 node_id 且 PosteriorSamples 含 weight)。 */
    public static boolean isTc27Delivery(File excel) {
        return hasHeader(excel, "ParameterDictionary", "node_id")
                && hasHeader(excel, "PosteriorSamples", "weight");
    }

    /** 统一入口:解析交付 Excel 并写出明细 JSON。成功返回 true。 */
    public static boolean read(File excel, File out, StringBuilder errorOut) {
        try (Workbook wb = WorkbookFactory.create(excel, null, true)) {
            Sheet dict = wb.getSheet("ParameterDictionary");
            Sheet samples = wb.getSheet("PosteriorSamples");
            Sheet manifest = wb.getSheet("Manifest");
            if (dict == null || samples == null) {
                fail(errorOut, "缺少 ParameterDictionary/PosteriorSamples sheet");
                return false;
            }

            // 1) ParameterDictionary 逐参数元数据(以 node_id 为键,保持表内顺序)
            List<String> headers = headerRow(dict);
            Map<String, Integer> col = colIndex(headers);
            int nameCol = requireCol(col, "node_id", errorOut);
            if (nameCol < 0) return false;
            int gkCol = col.getOrDefault("group_kind", -1);
            int cIdxCol = col.getOrDefault("c_index", -1);
            int coordCol = col.getOrDefault("coordinate", -1);
            int peCol = col.getOrDefault("point_estimate", -1);
            int lbCol = col.getOrDefault("lower_bound", -1);
            int ubCol = col.getOrDefault("upper_bound", -1);

            List<String> names = new ArrayList<>();
            List<Map<String, Object>> dictRows = new ArrayList<>();
            for (int r = 1; r <= dict.getLastRowNum(); r++) {
                Row row = dict.getRow(r);
                if (row == null) continue;
                String name = FMT.formatCellValue(row.getCell(nameCol)).trim();
                if (name.isEmpty()) continue;
                names.add(name);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("groupKind", gkCol >= 0 ? FMT.formatCellValue(row.getCell(gkCol)).trim() : "");
                d.put("c_index", cIdxCol >= 0 ? num(row.getCell(cIdxCol)) : null);
                d.put("coordinate", coordCol >= 0 ? num(row.getCell(coordCol)) : null);
                d.put("deterministicEstimate", peCol >= 0 ? num(row.getCell(peCol)) : null);
                d.put("lower_bound", lbCol >= 0 ? num(row.getCell(lbCol)) : null);
                d.put("upper_bound", ubCol >= 0 ? num(row.getCell(ubCol)) : null);
                dictRows.add(d);
            }
            if (names.isEmpty()) {
                fail(errorOut, "ParameterDictionary 无有效数据行");
                return false;
            }

            // 2) PosteriorSamples:weight 归一 + 各参数样本列(列名=node_id)
            List<String> sHeaders = headerRow(samples);
            Map<String, Integer> sCol = colIndex(sHeaders);
            int wCol = requireCol(sCol, "weight", errorOut);
            if (wCol < 0) return false;
            int n = names.size();
            double[] w = new double[0];
            List<double[]> sampleCols = new ArrayList<>();
            int[] sampleColIdx = new int[n];
            boolean[] hasSamples = new boolean[n];
            for (int j = 0; j < n; j++) {
                Integer ci = sCol.get(names.get(j));
                sampleColIdx[j] = ci == null ? -1 : ci;
                hasSamples[j] = ci != null;
            }
            List<Double> weights = new ArrayList<>();
            List<double[]> rows = new ArrayList<>();
            for (int r = 1; r <= samples.getLastRowNum(); r++) {
                Row row = samples.getRow(r);
                if (row == null) continue;
                Double wt = num(row.getCell(wCol));
                if (wt == null) continue;
                double[] vals = new double[n];
                boolean any = false;
                for (int j = 0; j < n; j++) {
                    Double v = sampleColIdx[j] >= 0 ? num(row.getCell(sampleColIdx[j])) : null;
                    vals[j] = v == null ? Double.NaN : v;
                    if (v != null) any = true;
                }
                if (!any) continue;
                weights.add(wt);
                rows.add(vals);
            }
            int ns = rows.size();
            double wSum = 0;
            for (double x : weights) wSum += x;
            if (ns == 0 || wSum <= 0) {
                fail(errorOut, "PosteriorSamples 无有效样本或权重和为0");
                return false;
            }

            // 3) 加权统计:均值/中位数/2.5%/97.5% 分位数(MATLAB同款:排序后累计权重>=q的首个样本)
            List<Map<String, Object>> table = new ArrayList<>();
            for (int j = 0; j < n; j++) {
                Map<String, Object> d = dictRows.get(j);
                Map<String, Object> row = new LinkedHashMap<>();
                String name = names.get(j);
                row.put("name", name);
                int us = name.lastIndexOf('_');
                row.put("baseName", us > 0 ? name.substring(0, us) : name);
                row.put("groupKind", d.get("groupKind"));
                row.put("c_index", d.get("c_index"));
                row.put("coordinate", d.get("coordinate"));
                row.put("deterministicEstimate", d.get("deterministicEstimate"));
                row.put("lower_bound", d.get("lower_bound"));
                row.put("upper_bound", d.get("upper_bound"));
                if (hasSamples[j]) {
                    double[][] sw = new double[ns][2];
                    for (int i = 0; i < ns; i++) {
                        sw[i][0] = rows.get(i)[j];
                        sw[i][1] = weights.get(i) / wSum;
                    }
                    java.util.Arrays.sort(sw, (a, b) -> Double.compare(a[0], b[0]));
                    double mean = 0;
                    double cs = 0;
                    Double med = null, q025 = null, q975 = null;
                    for (int i = 0; i < ns; i++) {
                        mean += sw[i][0] * sw[i][1];
                        cs += sw[i][1];
                        if (med == null && cs >= 0.50) med = sw[i][0];
                        if (q025 == null && cs >= 0.025) q025 = sw[i][0];
                        if (q975 == null && cs >= 0.975) q975 = sw[i][0];
                    }
                    row.put("posteriorMean", mean);
                    row.put("posteriorMedian", med);
                    row.put("posteriorQ025", q025);
                    row.put("posteriorQ975", q975);
                    row.put("credibleWidth95", (q975 == null || q025 == null) ? null : q975 - q025);
                } else {
                    // 旧交付无该参数样本列:与MATLAB适配器一致的缺省行为是报错;这里给出空值让前端按需展示
                    row.put("posteriorMean", null);
                    row.put("posteriorMedian", null);
                    row.put("posteriorQ025", null);
                    row.put("posteriorQ975", null);
                    row.put("credibleWidth95", null);
                }
                table.add(row);
            }

            // 4) Manifest:表头即键名,首数据行即值(与 MATLAB readtable+取首行 同语义)
            Map<String, Object> mf = new LinkedHashMap<>();
            if (manifest != null) {
                List<String> mHeaders = headerRow(manifest);
                Row first = manifest.getRow(1);
                if (first != null) {
                    for (int c = 0; c < mHeaders.size(); c++) {
                        String k = mHeaders.get(c);
                        if (k.isEmpty()) continue;
                        mf.put(k, FMT.formatCellValue(first.getCell(c)).trim());
                    }
                }
            }

            Map<String, Object> view = new LinkedHashMap<>();
            view.put("parameterTable", table);
            Map<String, Object> delivery = new LinkedHashMap<>();
            delivery.put("manifest", mf);
            view.put("delivery", delivery);

            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) Files.createDirectories(parent.toPath());
            Files.write(out.toPath(),
                    new ObjectMapper().writerWithDefaultPrettyPrinter()
                            .writeValueAsString(view).getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            fail(errorOut, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return false;
        }
    }

    /** 探测某 sheet 表头是否含指定列名(轻量探测,不做完整解析)。 */
    private static boolean hasHeader(File excel, String sheet, String column) {
        try (Workbook wb = WorkbookFactory.create(excel, null, true)) {
            Sheet sh = wb.getSheet(sheet);
            if (sh == null) return false;
            for (String h : headerRow(sh)) {
                if (column.equals(h)) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> headerRow(Sheet sheet) {
        List<String> out = new ArrayList<>();
        Row r = sheet.getRow(0);
        if (r == null) return out;
        for (int c = 0; c < r.getLastCellNum(); c++) {
            out.add(FMT.formatCellValue(r.getCell(c)).trim());
        }
        return out;
    }

    private static Map<String, Integer> colIndex(List<String> headers) {
        Map<String, Integer> m = new TreeMap<>();
        for (int i = 0; i < headers.size(); i++) {
            if (!headers.get(i).isEmpty()) m.putIfAbsent(headers.get(i), i);
        }
        return m;
    }

    private static int requireCol(Map<String, Integer> col, String name, StringBuilder errorOut) {
        Integer i = col.get(name);
        if (i == null) {
            fail(errorOut, "缺少必需列: " + name);
            return -1;
        }
        return i;
    }

    private static Double num(org.apache.poi.ss.usermodel.Cell cell) {
        if (cell == null) return null;
        try {
            switch (cell.getCellType()) {
                case NUMERIC: return cell.getNumericCellValue();
                case STRING:
                    String s = cell.getStringCellValue().trim();
                    return s.isEmpty() ? null : Double.parseDouble(s);
                case FORMULA:
                    try { return cell.getNumericCellValue(); } catch (Exception ignore) { return null; }
                default: return null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static void fail(StringBuilder errorOut, String msg) {
        if (errorOut != null) errorOut.append(msg);
    }
}

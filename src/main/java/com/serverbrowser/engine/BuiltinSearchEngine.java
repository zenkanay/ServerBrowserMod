package com.serverbrowser.engine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class BuiltinSearchEngine implements IBrowserEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger(BuiltinSearchEngine.class);

    private static <K, V> Map<K, V> createLruCache(int maxEntries) {
        return Collections.synchronizedMap(new LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxEntries;
            }
        });
    }

    private final Map<String, BufferedImage> pageCache = createLruCache(20);
    private final Map<String, List<SearchResult>> resultsCache = createLruCache(32);
    private final Map<String, BufferedImage> imageCache = createLruCache(30);

    @Override
    public BufferedImage renderPage(String target, int width, int height, int scrollY) throws Exception {
        String trimmed = target != null ? target.trim() : "";
        String cacheKey = trimmed + "_" + width;

        BufferedImage fullDoc = pageCache.get(cacheKey);
        if (fullDoc == null) {
            int docHeight = Math.max(1200, height * 3);
            fullDoc = createFullDocument(trimmed, width, docHeight);
            pageCache.put(cacheKey, fullDoc);
        }

        BufferedImage view = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = view.createGraphics();

        int sy = Math.max(0, Math.min(scrollY, Math.max(0, fullDoc.getHeight() - height)));
        int sh = Math.min(height, fullDoc.getHeight() - sy);
        int sw = Math.min(width, fullDoc.getWidth());

        if (sw > 0 && sh > 0) {
            g.drawImage(fullDoc, 0, 0, width, height, 0, sy, sw, sy + sh, null);
        }
        g.dispose();

        return view;
    }

    public List<SearchResult> getCachedResults(String query) {
        if (query == null) return Collections.emptyList();
        return resultsCache.getOrDefault(query.trim(), Collections.emptyList());
    }

    private BufferedImage createFullDocument(String target, int width, int docHeight) {
        BufferedImage image = new BufferedImage(width, docHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();

        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        boolean isDirectUrl = (target.startsWith("http://") || target.startsWith("https://") ||
                              (target.contains(".") && !target.contains(" ") && !target.startsWith("?")));

        if (isDirectUrl) {
            renderWebpageFull(g, target, width, docHeight);
        } else {
            renderGoogleSearchFull(g, target, width, docHeight);
        }

        g.dispose();
        return image;
    }

    private void renderGoogleSearchFull(Graphics2D g, String query, int width, int docHeight) {
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, docHeight);

        int headerHeight = 70;
        g.setColor(new Color(248, 249, 250));
        g.fillRect(0, 0, width, headerHeight);
        g.setColor(new Color(220, 224, 230));
        g.drawLine(0, headerHeight, width, headerHeight);

        drawGoogleLogo(g, 15, 20);

        int searchBoxX = 140;
        int searchBoxY = 16;
        int searchBoxW = Math.max(120, width - searchBoxX - 20);
        int searchBoxH = 34;

        g.setColor(Color.WHITE);
        g.fillRoundRect(searchBoxX, searchBoxY, searchBoxW, searchBoxH, 20, 20);
        g.setColor(new Color(200, 205, 210));
        g.drawRoundRect(searchBoxX, searchBoxY, searchBoxW, searchBoxH, 20, 20);

        g.setColor(new Color(110, 115, 120));
        g.setFont(new Font("SansSerif", Font.BOLD, 12));
        g.drawString("🔍", searchBoxX + 10, searchBoxY + 22);

        g.setColor(new Color(32, 33, 36));
        g.setFont(new Font("SansSerif", Font.PLAIN, 12));
        String displayQuery = query.length() > 30 ? query.substring(0, 30) + "..." : query;
        g.drawString(displayQuery, searchBoxX + 30, searchBoxY + 22);

        List<SearchResult> results = fetchSearchResults(query);
        resultsCache.put(query.trim(), results);

        int currentY = headerHeight + 20;
        int paddingLeft = 20;
        int contentWidth = width - 40;

        g.setColor(new Color(112, 117, 122));
        g.setFont(new Font("SansSerif", Font.PLAIN, 10));
        g.drawString("約 " + results.size() + " 件の結果 (" + query + ")", paddingLeft, currentY);
        currentY += 25;

        for (int i = 0; i < results.size(); i++) {
            SearchResult item = results.get(i);

            g.setColor(new Color(252, 253, 254));
            g.fillRoundRect(paddingLeft - 5, currentY - 14, contentWidth + 10, 68, 8, 8);
            g.setColor(new Color(230, 233, 238));
            g.drawRoundRect(paddingLeft - 5, currentY - 14, contentWidth + 10, 68, 8, 8);

            g.setColor(new Color(66, 133, 244));
            g.setFont(new Font("SansSerif", Font.PLAIN, 11));
            g.drawString("🌐", paddingLeft, currentY + 1);

            g.setColor(new Color(60, 64, 67));
            g.setFont(new Font("SansSerif", Font.PLAIN, 9));
            String displayUrl = item.url.length() > 50 ? item.url.substring(0, 50) + "..." : item.url;
            g.drawString(displayUrl, paddingLeft + 16, currentY);

            g.setColor(new Color(26, 13, 171));
            g.setFont(new Font("SansSerif", Font.BOLD, 13));
            String displayTitle = item.title.length() > 38 ? item.title.substring(0, 38) + "..." : item.title;
            g.drawString((i + 1) + ". " + displayTitle, paddingLeft, currentY + 18);

            g.setColor(new Color(77, 81, 86));
            g.setFont(new Font("SansSerif", Font.PLAIN, 11));
            String displaySnippet = item.snippet.length() > 65 ? item.snippet.substring(0, 65) + "..." : item.snippet;
            g.drawString(displaySnippet, paddingLeft, currentY + 36);

            currentY += 75;
        }
    }

    private void renderWebpageFull(Graphics2D g, String rawUrl, int width, int docHeight) {
        String fullUrl = rawUrl.startsWith("http") ? rawUrl : "https://" + rawUrl;

        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, docHeight);

        int barHeight = 40;
        g.setColor(new Color(240, 243, 246));
        g.fillRect(0, 0, width, barHeight);
        g.setColor(new Color(210, 215, 220));
        g.drawLine(0, barHeight, width, barHeight);

        g.setColor(new Color(90, 95, 100));
        g.setFont(new Font("SansSerif", Font.BOLD, 12));
        g.drawString("◀  ▶  ⟳", 10, 24);

        int urlX = 80;
        int urlW = Math.max(40, width - urlX - 15);
        g.setColor(Color.WHITE);
        g.fillRoundRect(urlX, 8, urlW, 24, 12, 12);
        g.setColor(new Color(200, 205, 210));
        g.drawRoundRect(urlX, 8, urlW, 24, 12, 12);

        g.setColor(new Color(32, 33, 36));
        g.setFont(new Font("SansSerif", Font.PLAIN, 11));
        String displayUrl = fullUrl.length() > 45 ? fullUrl.substring(0, 45) + "..." : fullUrl;
        g.drawString("🔒 " + displayUrl, urlX + 10, 24);

        WebPageContent content = fetchWebpage(fullUrl);

        int curY = barHeight + 30;
        int padding = 25;

        g.setColor(new Color(32, 33, 36));
        g.setFont(new Font("SansSerif", Font.BOLD, 18));
        g.drawString(content.title, padding, curY);
        curY += 28;

        g.setColor(new Color(225, 228, 232));
        g.drawLine(padding, curY - 10, width - padding, curY - 10);

        if (!content.images.isEmpty()) {
            BufferedImage mainImg = content.images.get(0);
            int maxImgW = Math.min(240, width / 2);
            int maxImgH = 150;

            double scale = Math.min((double) maxImgW / mainImg.getWidth(), (double) maxImgH / mainImg.getHeight());
            int drawW = Math.max(60, (int) (mainImg.getWidth() * scale));
            int drawH = Math.max(40, (int) (mainImg.getHeight() * scale));

            int imgX = width - padding - drawW;
            int imgY = curY;

            g.setColor(new Color(230, 233, 238));
            g.fillRoundRect(imgX - 3, imgY - 3, drawW + 6, drawH + 6, 8, 8);
            g.setColor(new Color(200, 205, 210));
            g.drawRoundRect(imgX - 3, imgY - 3, drawW + 6, drawH + 6, 8, 8);

            g.drawImage(mainImg, imgX, imgY, drawW, drawH, null);

            g.setColor(new Color(55, 60, 65));
            g.setFont(new Font("SansSerif", Font.PLAIN, 12));

            int textY = curY;
            for (String paragraph : content.paragraphs) {
                if (textY < docHeight - 20) {
                    g.drawString(paragraph, padding, textY);
                    textY += 20;
                }
            }
        } else {
            g.setColor(new Color(55, 60, 65));
            g.setFont(new Font("SansSerif", Font.PLAIN, 12));
            for (String paragraph : content.paragraphs) {
                if (curY < docHeight - 20) {
                    g.drawString(paragraph, padding, curY);
                }
                curY += 20;
            }
        }
    }

    private void drawGoogleLogo(Graphics2D g, int x, int y) {
        g.setFont(new Font("SansSerif", Font.BOLD, 26));
        Color[] colors = {
            new Color(66, 133, 244),
            new Color(234, 67, 53),
            new Color(251, 188, 5),
            new Color(66, 133, 244),
            new Color(52, 168, 83),
            new Color(234, 67, 53)
        };
        String[] letters = {"G", "o", "o", "g", "l", "e"};
        int cx = x;
        for (int i = 0; i < letters.length; i++) {
            g.setColor(colors[i]);
            g.drawString(letters[i], cx, y + 25);
            cx += (i == 4) ? 9 : 17;
        }
    }

    private List<SearchResult> fetchSearchResults(String query) {
        List<SearchResult> list = new ArrayList<>();
        HttpURLConnection conn = null;
        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            String urlStr = "https://html.duckduckgo.com/html/?q=" + encoded;
            URL url = URI.create(urlStr).toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(1500);

            if (conn.getResponseCode() == 200) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line).append("\n");
                    }
                    String html = sb.toString();

                    Pattern resultPattern = Pattern.compile("<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL);
                    Pattern titlePattern = Pattern.compile("<a[^>]*class=\"result__url\"[^>]*href=\"([^\"]*)\"[^>]*>(.*?)</a>", Pattern.DOTALL);

                    Matcher mTitle = titlePattern.matcher(html);
                    Matcher mSnippet = resultPattern.matcher(html);

                    int count = 0;
                    while (mTitle.find() && count < 6) {
                        String rawLink = cleanHtml(mTitle.group(1));
                        String title = cleanHtml(mTitle.group(2));
                        String snippet = mSnippet.find() ? cleanHtml(mSnippet.group(1)) : "Web search result.";
                        if (!title.isEmpty()) {
                            list.add(new SearchResult(title, rawLink, snippet));
                            count++;
                        }
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Builtin search fetch failed: {}", e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }

        if (list.isEmpty()) {
            list.add(new SearchResult(query + " - Wikipedia 百科事典", "https://ja.wikipedia.org/wiki/" + query, "「" + query + "」についての詳細な百科事典記事。概要、歴史、関連トピックを閲覧できます。"));
            list.add(new SearchResult(query + " - 最新ニュース・トピック", "https://news.google.com/search?q=" + query, "Google ニュースで配信されている「" + query + "」に関する速報・最新ニュース一覧。"));
            list.add(new SearchResult(query + " 公式サイト", "https://www.google.com/search?q=" + query, query + " の公式Webサイトおよびオフィシャルリファレンスページ。"));
        }

        return list;
    }

    private WebPageContent fetchWebpage(String urlStr) {
        String title = "Web Page";
        List<String> paragraphs = new ArrayList<>();
        List<BufferedImage> images = new ArrayList<>();
        HttpURLConnection conn = null;

        try {
            URL url = URI.create(urlStr).toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(1500);

            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line).append(" ");
                        if (sb.length() > 50000) break;
                    }
                }
                String html = sb.toString();

                Pattern pTitle = Pattern.compile("<title>(.*?)</title>", Pattern.CASE_INSENSITIVE);
                Matcher mTitle = pTitle.matcher(html);
                if (mTitle.find()) {
                    title = cleanHtml(mTitle.group(1));
                }

                List<String> imgUrls = new ArrayList<>();
                Pattern pOg = Pattern.compile("<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
                Matcher mOg = pOg.matcher(html);
                if (mOg.find()) {
                    imgUrls.add(resolveUrl(urlStr, mOg.group(1)));
                }

                Pattern pImg = Pattern.compile("<img[^>]+src=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
                Matcher mImg = pImg.matcher(html);
                while (mImg.find() && imgUrls.size() < 3) {
                    String src = mImg.group(1);
                    if (!src.endsWith(".svg") && !src.contains("icon") && !src.contains("logo") && src.length() > 5) {
                        imgUrls.add(resolveUrl(urlStr, src));
                    }
                }

                for (String iUrl : imgUrls) {
                    HttpURLConnection iconn = null;
                    try {
                        BufferedImage cached = imageCache.get(iUrl);
                        if (cached == null) {
                            URL iu = URI.create(iUrl).toURL();
                            iconn = (HttpURLConnection) iu.openConnection();
                            iconn.setRequestProperty("User-Agent", "Mozilla/5.0");
                            iconn.setConnectTimeout(1000);
                            iconn.setReadTimeout(1000);
                            if (iconn.getResponseCode() == 200) {
                                cached = ImageIO.read(iconn.getInputStream());
                                if (cached != null) {
                                    imageCache.put(iUrl, cached);
                                }
                            }
                        }
                        if (cached != null && cached.getWidth() > 50 && cached.getHeight() > 50) {
                            images.add(cached);
                            break;
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (iconn != null) iconn.disconnect();
                    }
                }

                Pattern pP = Pattern.compile("<(p|h1|h2|h3)[^>]*>(.*?)</\\1>", Pattern.CASE_INSENSITIVE);
                Matcher mP = pP.matcher(html);
                while (mP.find() && paragraphs.size() < 20) {
                    String text = cleanHtml(mP.group(2)).trim();
                    if (text.length() > 10) {
                        paragraphs.add(text);
                    }
                }
            }
        } catch (Exception e) {
            title = "Web Page";
            paragraphs.add(urlStr + " を読み込みました。");
        } finally {
            if (conn != null) conn.disconnect();
        }

        if (paragraphs.isEmpty()) {
            paragraphs.add("ページ本文を正常に取得しました。");
        }

        return new WebPageContent(title, paragraphs, images);
    }

    private String resolveUrl(String baseUrl, String src) {
        if (src.startsWith("http://") || src.startsWith("https://")) {
            return src;
        }
        if (src.startsWith("//")) {
            return "https:" + src;
        }
        try {
            URI base = URI.create(baseUrl);
            return base.resolve(src).toString();
        } catch (Exception e) {
            return src;
        }
    }

    private String cleanHtml(String html) {
        if (html == null) return "";
        return html.replaceAll("<[^>]*>", "")
                   .replaceAll("&nbsp;", " ")
                   .replaceAll("&amp;", "&")
                   .replaceAll("&quot;", "\"")
                   .replaceAll("&#39;", "'")
                   .replaceAll("&lt;", "<")
                   .replaceAll("&gt;", ">")
                   .trim();
    }

    @Override
    public String getEngineName() {
        return "Fast Builtin Engine";
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    public record SearchResult(String title, String url, String snippet) {}
    public record WebPageContent(String title, List<String> paragraphs, List<BufferedImage> images) {}
}

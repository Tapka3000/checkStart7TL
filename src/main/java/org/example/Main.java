package org.example;

import com.microsoft.playwright.*;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * Обходит весь сайт, делает скриншоты страниц (viewport 1920x1080),
 * перед скриншотом:
 * - нажимает «Принять всё» в cookie-плашке (если есть),
 * - выбирает тип сайта «Расширенный» (если панель открыта) и при необходимости закрывает tl-panel,
 * - повторно закрывает cookie после скролла; перед скриншотом пишет в лог состояние панели.
 */
public class Main {

    private static final int COOKIE_PANEL_HIDE_TIMEOUT_MS = 10_000;
    /** Панель {@code .cookie-panel--hidden}: transition transform 1,0 s в CSS шаблона — запас перед скриншотом. */
    private static final int COOKIE_PANEL_TRANSITION_MS = 1_000;
    /** Панель иногда появляется только после скролла — ждём кнопку перед вторым закрытием. */
    private static final int COOKIE_PANEL_ACCEPT_LATE_TIMEOUT_MS = 6_000;

    /** «Accept all» по позиции в DOM (как в DevTools); хрупко, если меняется порядок div. */
    private static final String COOKIE_ACCEPT_BUTTON_XPATH = "xpath=/html/body/div[3]/form/div[2]/button[1]";

    /**
     * См. комментарий в {@code ScreenshotComparisonTest}: скрытая панель — часто только {@code <template>}, без узла {@code .cookie-panel} в документе.
     */
    private static final String JS_COOKIE_PANEL_NOT_BLOCKING_SCREENSHOT =
            "() => {\n"
                    + "  function cookiePanelBlocks(el) {\n"
                    + "    if (!el) return false;\n"
                    + "    if (el.classList.contains('cookie-panel--hidden')) return false;\n"
                    + "    const s = getComputedStyle(el);\n"
                    + "    if (s.display === 'none' || s.visibility === 'hidden') return false;\n"
                    + "    const op = parseFloat(s.opacity);\n"
                    + "    if (!isNaN(op) && op <= 0.01) return false;\n"
                    + "    const r = el.getBoundingClientRect();\n"
                    + "    if (r.width < 1 || r.height < 1) return false;\n"
                    + "    return true;\n"
                    + "  }\n"
                    + "  const panels = document.querySelectorAll('.cookie-panel');\n"
                    + "  for (let i = 0; i < panels.length; i++) {\n"
                    + "    if (cookiePanelBlocks(panels[i])) return false;\n"
                    + "  }\n"
                    + "  return true;\n"
                    + "}";

    private static final String JS_DISMISS_ALL_COOKIE_PANELS =
            "() => {\n"
                    + "  function cookiePanelBlocks(el) {\n"
                    + "    if (!el) return false;\n"
                    + "    if (el.classList.contains('cookie-panel--hidden')) return false;\n"
                    + "    const s = getComputedStyle(el);\n"
                    + "    if (s.display === 'none' || s.visibility === 'hidden') return false;\n"
                    + "    const op = parseFloat(s.opacity);\n"
                    + "    if (!isNaN(op) && op <= 0.01) return false;\n"
                    + "    const r = el.getBoundingClientRect();\n"
                    + "    if (r.width < 1 || r.height < 1) return false;\n"
                    + "    return true;\n"
                    + "  }\n"
                    + "  const panels = document.querySelectorAll('.cookie-panel');\n"
                    + "  let clicked = false;\n"
                    + "  for (let i = 0; i < panels.length; i++) {\n"
                    + "    const panel = panels[i];\n"
                    + "    if (!cookiePanelBlocks(panel)) continue;\n"
                    + "    const btn = panel.querySelector('button.cookie-panel__button--accept');\n"
                    + "    if (btn) { btn.click(); clicked = true; }\n"
                    + "  }\n"
                    + "  if (!clicked && typeof CookieAgreement !== 'undefined'\n"
                    + "      && CookieAgreement.panelContainer\n"
                    + "      && typeof CookieAgreement.handleSelectAll === 'function') {\n"
                    + "    CookieAgreement.handleSelectAll();\n"
                    + "  }\n"
                    + "}";

    private final Playwright playwright;
    private final Browser browser;
    private final BrowserContext context;
    private final Page page;

    private final String baseDomain;
    private final Set<String> visited = new HashSet<>();
    private final Queue<String> queue = new ArrayDeque<>();
    private final File outputDir;
    /** Пары (URL страницы, имя файла без .png) — выводятся после обхода для вставки в PAGES_TO_CHECK. */
    private final List<String[]> screenshotList = new ArrayList<>();

    public Main(String startUrl, String outputDirPath) throws URISyntaxException {
        this.playwright = Playwright.create();
        this.browser = playwright.chromium().launch(
                new BrowserType.LaunchOptions().setHeadless(true)
        );
        this.context = browser.newContext(
                new Browser.NewContextOptions()
                        .setViewportSize(1920, 1080) // ширина 1920
        );
        this.page = context.newPage();

        URI uri = new URI(startUrl);
        seedTravellineCookieConsent(uri);
        this.baseDomain = uri.getScheme() + "://" + uri.getHost();

        this.queue.add(startUrl);

        this.outputDir = new File(outputDirPath);
        if (!this.outputDir.exists()) {
            this.outputDir.mkdirs();
        }
    }

    public void crawl() {
        try {
            while (!queue.isEmpty()) {
                String url = queue.poll();
                if (url == null || visited.contains(url)) continue;
                visited.add(url);

                System.out.println("Обработка: " + url);

                try {
                    page.navigate(url, new Page.NavigateOptions()
                            .setWaitUntil(WaitUntilState.NETWORKIDLE));

                    // Небольшая задержка на рендер
                    page.waitForTimeout(1000);

                    String pageSource = page.content();
                    Document doc = Jsoup.parse(pageSource, url);

                    String h1Text = extractH1(doc);
                    if (h1Text == null || h1Text.isBlank()) {
                        h1Text = "no-h1";
                    }
                    String fileName = buildUniqueFileName(h1Text);

                    takeScreenshot(url, fileName);

                    String nameWithoutExt = fileName.replaceFirst("\\.png$", "");
                    screenshotList.add(new String[]{url, nameWithoutExt});

                    collectLinks(doc, url);

                } catch (Exception e) {
                    System.err.println("Ошибка при обработке " + url + ": " + e.getMessage());
                }
            }

            for (int i = 0; i < screenshotList.size(); i++) {
                String[] pair = screenshotList.get(i);
                String line = "new String[]{\"" + pair[0] + "\", \"" + pair[1] + "\"}";
                if (i < screenshotList.size() - 1) {
                    line += ",";
                }
                System.out.println(line);
            }
        } finally {
            try {
                context.close();
            } catch (Exception ignored) {
            }
            try {
                browser.close();
            } catch (Exception ignored) {
            }
            try {
                playwright.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String extractH1(Document doc) {
        Element h1 = doc.selectFirst("h1");
        return h1 != null ? h1.text().trim() : null;
    }

    private String buildUniqueFileName(String h1Text) {
        String baseName = h1Text
                .replaceAll("[\\\\/:*?\"<>|]", " ")
                .replaceAll("\\s+", " ")
                .trim();

        if (baseName.isEmpty()) {
            baseName = "page";
        }

        String candidate = baseName + ".png";
        int counter = 1;
        while (new File(outputDir, candidate).exists()) {
            candidate = baseName + " (" + counter++ + ").png";
        }
        return candidate;
    }

    private void takeScreenshot(String pageUrl, String fileName) throws IOException {
        // 0) Если есть панель cookie — нажимаем кнопку --accept (если уже в DOM)
        acceptCookiesIfPresent(0);

        // 1) Режим «Расширенный» только если tl-panel открыта; после выбора — закрыть панель
        if (selectExtendedModeIfExists()) {
            closeTlPanelIfOpened();
        }

        // 1) Ждём 5 секунд перед началом скролла
        page.waitForTimeout(5000);

        // 2) Плавно скроллим страницу вниз, чтобы подгрузить ленивый контент
        page.evaluate(
                "async () => {" +
                        "  const delay = ms => new Promise(r => setTimeout(r, ms));" +
                        "  const height = window.innerHeight;" +
                        "  let total = document.body.scrollHeight || document.documentElement.scrollHeight;" +
                        "  let position = 0;" +
                        "  while (position + height < total) {" +
                        "    position += height * 0.8;" +
                        "    window.scrollTo(0, position);" +
                        "    await delay(300);" +
                        "    total = document.body.scrollHeight || document.documentElement.scrollHeight;" +
                        "  }" +
                        "}"
        );

        // 3) Возвращаемся в начало страницы
        page.evaluate("window.scrollTo(0, 0);");

        // 3b) Панель может появиться после скролла — закрываем снова перед скриншотом
        acceptCookiesIfPresent(COOKIE_PANEL_ACCEPT_LATE_TIMEOUT_MS);
        logCookiePanelBeforeScreenshot(pageUrl);

        // 4) Делаем скриншот всей страницы
        Path path = Paths.get(outputDir.getAbsolutePath(), fileName);
        page.screenshot(new Page.ScreenshotOptions()
                .setPath(path)
                .setFullPage(true));
        System.out.println("Сохранен скриншот: " + path.toAbsolutePath());
    }

    /**
     * @param maxWaitForAcceptButtonMs 0 — только если кнопка уже видна; &gt; 0 — ждать появления (после скролла).
     */
    private void acceptCookiesIfPresent(int maxWaitForAcceptButtonMs) {
        try {
            Locator accept = page.locator(
                    ".cookie-panel:not(.cookie-panel--hidden) button.cookie-panel__button--accept"
            ).first();
            Locator xpathAccept = page.locator(COOKIE_ACCEPT_BUTTON_XPATH);

            if (maxWaitForAcceptButtonMs > 0) {
                try {
                    accept.waitFor(new Locator.WaitForOptions()
                            .setState(WaitForSelectorState.VISIBLE)
                            .setTimeout(maxWaitForAcceptButtonMs));
                } catch (PlaywrightException e) {
                    try {
                        xpathAccept.waitFor(new Locator.WaitForOptions()
                                .setState(WaitForSelectorState.VISIBLE)
                                .setTimeout(maxWaitForAcceptButtonMs));
                    } catch (PlaywrightException e2) {
                        return;
                    }
                }
            } else {
                boolean byClass = accept.count() > 0 && accept.isVisible();
                boolean byXpath = xpathAccept.count() > 0;
                if (!byClass && !byXpath) {
                    return;
                }
            }

            boolean classVisible = accept.count() > 0 && accept.isVisible();
            if (classVisible) {
                accept.scrollIntoViewIfNeeded();
            } else if (xpathAccept.count() > 0) {
                xpathAccept.first().scrollIntoViewIfNeeded();
            }

            if (!classVisible && xpathAccept.count() > 0) {
                try {
                    xpathAccept.first().click(new Locator.ClickOptions().setForce(true));
                } catch (Exception ignored) {
                }
            }

            dismissCookiePanelViaDom();
            try {
                waitForCookiePanelDismissed();
            } catch (PlaywrightException first) {
                accept.click(new Locator.ClickOptions().setForce(true));
                waitForCookiePanelDismissed();
            }

            page.waitForTimeout(COOKIE_PANEL_TRANSITION_MS);
        } catch (Exception e) {
            System.err.println("Cookie-панель: не удалось дождаться скрытия после принятия: " + e.getMessage());
        }
    }

    /**
     * TravelLine cookie-agreement.js: при {@code cookie_panel=closed} панель не вставляется в DOM.
     * Имена и значения — из vendor/cookie-agreement.js (setCookie / handleSelectAll).
     */
    private void seedTravellineCookieConsent(URI pageUri) {
        try {
            String host = pageUri.getHost();
            if (host == null
                    || !(host.contains("travelline-web.com") || host.contains("travelline-web.ru"))) {
                return;
            }
            String cookieUrl = pageUri.getScheme() + "://" + host + "/";
            List<Cookie> cookies = new ArrayList<>();
            String[][] pairs = {
                    {"cookie_panel", "closed"},
                    {"performance_cookies", "true"},
                    {"functional_cookies", "true"},
                    {"targeting_cookies", "true"}
            };
            for (String[] p : pairs) {
                Cookie c = new Cookie(p[0], p[1]);
                c.url = cookieUrl;
                cookies.add(c);
            }
            context.addCookies(cookies);
        } catch (Exception ignored) {
        }
    }

    private void dismissCookiePanelViaDom() {
        page.evaluate(JS_DISMISS_ALL_COOKIE_PANELS);
    }

    private void waitForCookiePanelDismissed() {
        page.waitForFunction(
                JS_COOKIE_PANEL_NOT_BLOCKING_SCREENSHOT,
                null,
                new Page.WaitForFunctionOptions().setTimeout(COOKIE_PANEL_HIDE_TIMEOUT_MS));
    }

    private void logCookiePanelBeforeScreenshot(String pageUrl) {
        try {
            Object ok = page.evaluate(JS_COOKIE_PANEL_NOT_BLOCKING_SCREENSHOT);
            if (Boolean.TRUE.equals(ok)) {
                System.out.println("Все .cookie-панели скрыты или отсутствуют, скриншот: " + pageUrl);
            } else {
                System.out.println("Предупреждение: видимый .cookie-panel перед скриншотом: " + pageUrl);
            }
        } catch (Exception e) {
            System.err.println("Cookie-панель: не удалось проверить перед скриншотом: " + e.getMessage());
        }
    }

    /** @return true, если нажали «Расширенный» (нужно закрыть панель). */
    private boolean selectExtendedModeIfExists() {
        try {
            page.waitForTimeout(2000);

            Locator panelOpened = page.locator(".tl-panel.tl-panel--opened");
            if (panelOpened.count() == 0) {
                return false;
            }

            Locator header = page.locator("xpath=//*[@id=\"tl-panel-form\"]/div[1]/div[3]");
            if (header.count() == 0) {
                return false;
            }
            header.first().click(new Locator.ClickOptions().setForce(true));
            page.waitForTimeout(500);

            Locator extendedBtn = page.locator(
                    "xpath=//*[@id=\"tl-panel-form\"]/div[1]/div[3]//button[2]"
            );
            if (extendedBtn.count() == 0) {
                return false;
            }
            String ariaPressed = extendedBtn.first().getAttribute("aria-pressed");
            if ("true".equals(ariaPressed)) {
                return false;
            }

            extendedBtn.first().click(new Locator.ClickOptions().setForce(true));
            page.waitForTimeout(3000);
            return true;
        } catch (Exception e) {
            System.err.println("Не удалось выбрать режим 'Расширенный': " + e.getMessage());
            return false;
        }
    }

    private void closeTlPanelIfOpened() {
        try {
            Locator closeBtn = page.locator("button.tl-panel__control.tl-panel__control--close");
            if (closeBtn.count() > 0) {
                closeBtn.first().click(new Locator.ClickOptions().setForce(true));
                page.waitForTimeout(500);
            }
        } catch (Exception ignored) {
        }
    }

    private void collectLinks(Document doc, String currentUrl) throws URISyntaxException {
        Elements links = doc.select("a[href]");
        for (Element link : links) {
            String href = link.attr("href").trim();
            if (href.isEmpty() || href.startsWith("javascript:") || href.startsWith("#")) {
                continue;
            }

            String absUrl = link.attr("abs:href");
            if (absUrl.isEmpty()) {
                absUrl = resolveUrl(currentUrl, href);
            }

            if (absUrl == null) continue;

            // Пропускаем все URL, которые содержат /upload/ или /booking/
            if (absUrl.contains("/upload/") || absUrl.contains("/booking/")) {
                continue;
            }

            if (absUrl.startsWith(baseDomain) && !visited.contains(absUrl)) {
                queue.add(absUrl);
            }
        }
    }

    private String resolveUrl(String base, String relative) {
        try {
            URI baseUri = new URI(base);
            URI resolved = baseUri.resolve(relative);
            return resolved.toString();
        } catch (URISyntaxException e) {
            return null;
        }
    }

    public static void main(String[] args) throws Exception {
        String startUrl = args.length > 0 ? args[0] : "https://start7.travelline-web.com/";
        String outputDir = args.length > 1 ? args[1] : "screenshots";

        Main crawler = new Main(startUrl, outputDir);
        crawler.crawl();
    }
}

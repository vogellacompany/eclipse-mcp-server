package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.vogella.eclipse.mcp.core.McpToolResult;

/**
 * Drives a real headless Chromium against a page served from the test. Skipped where no Chrome, Chromium or Edge is
 * installed, because the bundle never downloads one.
 */
class WebToolsTest {

	private static final String FORM = """
			<!doctype html>
			<html><head><title>Greeter</title></head><body>
			<h1>Greeter</h1>
			<form id="form" onsubmit="event.preventDefault(); document.getElementById('out').textContent = 'Submitted ' + document.getElementById('name').value;">
			  <label for="name">Name</label> <input id="name" value="old">
			  <label for="color">Color</label>
			  <select id="color" onchange="document.getElementById('out').textContent = 'Color ' + this.value;">
			    <option value="r">Red</option><option value="g">Green</option>
			  </select>
			  <select id="frozen" disabled><option>Only</option></select>
			  <button type="button" id="greet" onclick="document.getElementById('out').textContent = 'Hello ' + document.getElementById('name').value;">Greet</button>
			  <button type="button" id="ask" onclick="document.getElementById('out').textContent = confirm('Sure?') ? 'yes' : 'no';">Ask</button>
			</form>
			<button type="button" id="later" onclick="setTimeout(() => alert('late'), 600)">Later</button>
			<fieldset disabled><input id="fenced" aria-label="Fenced"></fieldset>
			<input id="watched" aria-label="Watched" onchange="document.getElementById('out').textContent = 'Changed ' + this.value">
			<p id="out">nothing yet</p>
			<div hidden><button>Invisible</button></div>
			<details><summary>More</summary><button>Folded</button></details>
			<input type="file" id="upload" aria-label="Upload">
			<label for="upload" id="uploadLabel">Choose file</label>
			<div><button id="ghost" style="pointer-events: none">Ghost</button></div>
			<a id="away" href="/second" target="_blank">Elsewhere</a>
			<div inert><button id="behind">Behind</button></div>
			<button type="button" onclick="this.remove()">Remove me</button>
			<input id="age" type="number" value="41"> <input id="locked" value="fixed" readonly> <input id="off" disabled>
			<a href="/second">Next page</a>
			<button type="button" id="hold" onclick="fetch('/hold')">Hold</button>
			<button type="button" id="load" onclick="setTimeout(() => { document.getElementById('busy').hidden = true; document.getElementById('ready').hidden = false; }, 1500)">Load</button>
			<div id="busy">Working</div> <div id="ready" hidden>Loaded 3 items</div>
			<section id="left"><button type="button" onclick="document.getElementById('out').textContent = 'Left'">Stage</button></section>
			<section id="right"><button type="button" onclick="document.getElementById('out').textContent = 'Right'">Stage</button></section>
			<div id="overlay-host"></div>
			<shadow-greeter></shadow-greeter>
			<ul><li><shadow-tag><b>slotted</b></shadow-tag></li></ul>
			<script>
			customElements.define('shadow-tag', class extends HTMLElement {
			  connectedCallback() {
			    this.attachShadow({mode: 'open'}).innerHTML = '<button>Nested shadow</button><slot></slot>';
			  }
			});
			customElements.define('shadow-greeter', class extends HTMLElement {
			  connectedCallback() {
			    const root = this.attachShadow({mode: 'open'});
			    root.innerHTML = '<button>Shadow greet</button> <input aria-label="Shadow name">';
			    root.querySelector('button').onclick = () => document.getElementById('out').textContent = 'From the shadow';
			  }
			});
			</script>
			</body></html>""";

	private static final String SECOND = """
			<!doctype html><html><head><title>Second</title></head><body><p>Arrived</p>
			<button id="covered" style="position:relative">Under</button>
			<div style="position:fixed;inset:0;background:rgba(0,0,0,.3)" id="modal"></div>
			</body></html>""";

	private static final String STICKY = """
			<!doctype html><html><head><title>Sticky</title></head><body style="margin:0">
			<header id="bar" style="position:fixed;top:0;left:0;right:0;height:60px;background:#f00">Site header</header>
			<section id="tall" style="height:3000px;background:#00f">Tall</section>
			</body></html>""";

	private static final String FADE = """
			<!doctype html><html><head><title>Fade</title>
			<style>@keyframes in { from { opacity: 0 } to { opacity: 1 } } .panel { animation: in 1.5s linear }</style>
			</head><body style="margin:0;background:#fff">
			<button id="show" onclick="const p = document.createElement('div'); p.id = 'panel'; p.className = 'panel';
			  p.style.cssText = 'width:200px;height:200px;background:#f00'; document.body.append(p);
			  const q = document.createElement('div'); q.id = 'scripted'; q.style.cssText = 'width:200px;height:200px;background:#0f0;opacity:0';
			  document.body.append(q); const start = performance.now();
			  const step = now => { const t = Math.min(1, (now - start) / 1000); q.style.opacity = t; if (t < 1) requestAnimationFrame(step); };
			  requestAnimationFrame(step)">Show</button>
			</body></html>""";

	/** A pane header that is itself a button and holds a tool bar, whose menu renders into a shadow root, as VS Code's do. */
	private static final String PANES = """
			<!doctype html><html><head><title>Panes</title><style>.more { display: none } .row:hover .more { display: inline }</style></head><body>
			<div class="pane-header" role="button" aria-label="Changes Section" tabindex="0" style="width:400px;height:24px">
			  <h3>Changes</h3>
			  <ul role="toolbar"><li role="presentation"><div class="dropdown"><a class="label" role="button" aria-label="More Actions...">...</a></div></li></ul>
			</div>
			<div class="row" role="treeitem" style="width:300px;margin-top:200px">readme.md <a class="more" role="button" aria-label="Stage">+</a></div>
			<p id="out">nothing yet</p>
			<script>
			const out = t => document.getElementById('out').textContent = t;
			document.querySelector('.label').onclick = () => {
			  const host = document.createElement('div');
			  host.className = 'shadow-root-host';
			  host.style.cssText = 'position:fixed;top:0;left:0;width:0;height:0';
			  document.querySelector('.dropdown').append(host);
			  host.attachShadow({mode: 'open'}).innerHTML = `<style>:host { all: initial }</style>
			    <div class="context-view" style="position:fixed;top:60px;left:40px;width:200px;background:#eee"><ul role="menu">
			    <li role="presentation"><a class="item" role="menuitemcheckbox" aria-checked="true"><span>View as Tree</span></a></li>
			    <li role="presentation"><a class="item" id="pull" role="menuitem"><span>Pull</span></a></li></ul></div><slot></slot>`;
			  host.shadowRoot.getElementById('pull').onclick = e => { e.stopPropagation(); host.remove(); out('Pulled'); };
			};
			document.querySelector('.row').oncontextmenu = e => { e.preventDefault(); out('Menu, button ' + e.button); };
			</script></body></html>""";

	/** Containers that clip and undo scrolling, as an editor does, a real scroller, and buttons that move or are replaced. */
	private static final String SHIFTING = """
			<!doctype html><html><head><title>Shifting</title></head><body style="margin:0">
			<div id="clip" style="position:relative;overflow:hidden;width:400px;height:200px">
			  <div style="width:800px;height:600px"></div>
			  <button id="float" style="position:absolute;left:330px;top:170px" onclick="out('Floated. Clip at ' + this.parentNode.scrollLeft + ',' + this.parentNode.scrollTop)">Float</button>
			  <button id="below" style="position:absolute;left:10px;top:500px" onclick="out('Below')">Below</button>
			</div>
			<div id="list" style="overflow:auto;width:300px;height:100px"><div style="height:900px"></div><button id="deep" onclick="out('Deep')">Deep</button></div>
			<button id="shy" style="position:absolute;left:10px;top:400px" onmouseenter="this.style.left = '200px'" onclick="out('Caught')">Shy</button>
			<button id="swap" style="position:absolute;left:10px;top:440px" onmousedown="this.replaceWith(this.cloneNode(true))">Swap</button>
			<p id="out" style="position:absolute;top:480px">nothing yet</p>
			<script>const out = t => document.getElementById('out').textContent = t;</script>
			</body></html>""";

	/** Buttons that are drawn anew under the pointer, once and always, and a key that closes the page. */
	private static final String REDRAWN = """
			<!doctype html><html><head><title>Redrawn</title></head><body>
			<div id="once"><button>Trust</button></div><div id="always"><button>Never</button></div><p id="got"></p>
			<script>
			  function redraw(id, times) {
			    const button = document.querySelector('#' + id + ' button');
			    button.addEventListener('click', () => document.getElementById('got').textContent = 'took ' + id);
			    if (times > 0) button.addEventListener('mouseover', () => {
			      const fresh = button.cloneNode(true);
			      setTimeout(() => { button.replaceWith(fresh); redraw(id, times - 1); }, 0);
			    });
			  }
			  redraw('once', 1); redraw('always', 100000);
			  addEventListener('keydown', e => { if (e.key === 'F4') { const r = new XMLHttpRequest(); r.open('GET', '/close', false); r.send(); } });
			</script>
			</body></html>""";

	/** A frame of another site, and a field that behaves like xterm.js: it drops text while a key is down for it. */
	private static final String FRAMES = """
			<!doctype html><html><head><title>Frames</title></head><body>
			<input id="term" aria-label="Terminal"><input id="other" aria-label="Other"><p id="got"></p>
			<div id="frame"></div>
			<script>
			  const term = document.getElementById('term'); let down = false;
			  term.addEventListener('keydown', e => { down = true; if (e.key === 'F2') document.getElementById('other').focus(); });
			  term.addEventListener('keyup', () => down = false);
			  term.addEventListener('input', e => { if (!down) document.getElementById('got').textContent = 'got ' + e.data; });
			  const frame = document.createElement('iframe');
			  frame.src = 'http://localhost:' + location.port + '/second';
			  document.getElementById('frame').append(frame);
			</script>
			</body></html>""";

	/** The DevTools endpoint the page served at {@code /close} is closed through. */
	private static volatile String endpoint;

	private static final CountDownLatch RELEASE_SLOW = new CountDownLatch(1);

	private static final CountDownLatch RELEASE_HELD = new CountDownLatch(1);

	private static HttpServer server;
	private static String base;

	@BeforeAll
	static void serve() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> respond(exchange, switch (exchange.getRequestURI().getPath()) {
		case "/second" -> SECOND;
		case "/sticky" -> STICKY;
		case "/fade" -> FADE;
		case "/panes" -> PANES;
		case "/shifting" -> SHIFTING;
		case "/frames" -> FRAMES;
		case "/redrawn" -> REDRAWN;
		default -> FORM;
		}));
		// a server that holds its answer, as one stopped at a breakpoint does
		server.createContext("/slow", exchange -> {
			try {
				RELEASE_SLOW.await(30, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			respond(exchange, SECOND);
		});
		// a request that stays open for good, as an application such as VS Code keeps some
		server.createContext("/hold", exchange -> {
			try {
				RELEASE_HELD.await(60, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			respond(exchange, SECOND);
		});
		// closes the page that asks, which waits for the answer meanwhile, as an application that ends its own window
		server.createContext("/close", exchange -> {
			String pages = new String(URI.create(endpoint + "/json/list").toURL().openStream().readAllBytes(), StandardCharsets.UTF_8);
			var id = Pattern.compile("\"id\": \"([^\"]+)\"").matcher(pages);
			while (id.find()) {
				URI.create(endpoint + "/json/close/" + id.group(1)).toURL().openStream().close();
			}
			try {
				RELEASE_HELD.await(60, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			respond(exchange, SECOND);
		});
		server.setExecutor(Executors.newCachedThreadPool());
		server.start();
		base = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@AfterAll
	static void stop() throws Exception {
		RELEASE_SLOW.countDown();
		RELEASE_HELD.countDown();
		TestFixture.call("eclipse_web_close", Map.of());
		server.stop(0);
	}

	private static void respond(HttpExchange exchange, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
		exchange.sendResponseHeaders(200, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	private static Map<String, Object> open(String path) throws Exception {
		return openUrl(base + path);
	}

	private static Map<String, Object> openUrl(String url) throws Exception {
		McpToolResult result = TestFixture.call("eclipse_web_open", Map.of("url", url));
		// a machine without a browser, or one whose browser cannot start there, cannot run these tests
		Assumptions.assumeFalse(result.isError() && (result.text().contains("No Chrome, Chromium or Edge")
				|| result.text().contains("before it was ready") || result.text().contains("did not open its DevTools port")),
				"No usable browser: " + result.text());
		assertFalse(result.isError(), result.text());
		return TestFixture.parse(result.text());
	}

	private static String snapshot() throws Exception {
		return String.valueOf(TestFixture.callAndParse("eclipse_web_snapshot", Map.of()).get("snapshot"));
	}

	private static String ref(String snapshot, String line) {
		Matcher matcher = Pattern.compile(Pattern.quote(line) + ".*?\\[ref=(e\\d+)\\]").matcher(snapshot);
		assertTrue(matcher.find(), "No '" + line + "' in\n" + snapshot);
		return matcher.group(1);
	}

	@Test
	void opensTypesClicksAndFollowsALink() throws Exception {
		Map<String, Object> opened = open("/");
		assertEquals("Greeter", opened.get("title"));
		assertEquals(Integer.valueOf(200), opened.get("status"));
		assertEquals(Boolean.TRUE, opened.get("settled"));

		String snapshot = snapshot();
		assertTrue(snapshot.contains("- heading \"Greeter\" [level=1]"), snapshot);
		assertTrue(snapshot.contains("- textbox \"Name\""), snapshot);
		assertTrue(snapshot.contains(": \"old\""), snapshot);
		assertTrue(snapshot.contains("- combobox \"Color\""), snapshot);
		assertTrue(snapshot.contains("- text: \"nothing yet\""), snapshot);
		assertFalse(snapshot.contains("Invisible"), snapshot);
		assertFalse(snapshot.contains("Folded"), snapshot);
		assertTrue(snapshot.contains("button \"Nested shadow\""), snapshot);
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#behind")), "inert");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#upload")), "file chooser");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#uploadLabel")), "file chooser");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#ghost")), "covered by div");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#away")), "new tab");

		Map<String, Object> typed = TestFixture.callAndParse("eclipse_web_type",
				Map.of("ref", ref(snapshot, "textbox \"Name\""), "text", "Lars"));
		assertEquals("Lars", typed.get("value"));
		assertEquals(Boolean.FALSE, typed.get("navigated"));

		Map<String, Object> clicked = TestFixture.callAndParse("eclipse_web_click",
				Map.of("ref", ref(snapshot, "button \"Greet\"")));
		assertEquals("button", clicked.get("clicked"));
		assertTrue(snapshot().contains("Hello Lars"), snapshot());

		TestFixture.callAndParse("eclipse_web_type", Map.of("selector", "#name", "text", "Eclipse", "submit", Boolean.TRUE));
		assertTrue(snapshot().contains("Submitted Eclipse"), snapshot());

		assertEquals("42", TestFixture.callAndParse("eclipse_web_type", Map.of("selector", "#age", "text", "42")).get("value"));
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type",
				Map.of("selector", "#age", "text", "1", "clear", Boolean.FALSE)), "cannot be appended");
		assertEquals("", TestFixture.callAndParse("eclipse_web_type", Map.of("selector", "#age", "text", "")).get("value"));
		TestFixture.callAndParse("eclipse_web_type", Map.of("selector", "#watched", "text", "now"));
		assertTrue(snapshot().contains("Changed now"), "typing raises change");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#locked", "text", "x")), "read-only");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#off", "text", "x")), "disabled");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#off")), "disabled");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "a[")), "not a valid CSS selector");

		Map<String, Object> chosen = TestFixture.callAndParse("eclipse_web_type",
				Map.of("selector", "#color", "text", "Green"));
		assertEquals("g", chosen.get("value"));
		assertEquals("g", TestFixture.callAndParse("eclipse_web_type", Map.of("selector", "#color", "text", "green")).get("value"));
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#color", "text", "e")),
				"several options");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#frozen", "text", "Only")),
				"disabled");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#fenced", "text", "x")),
				"disabled");
		assertTrue(snapshot().contains("Color g"), snapshot());

		TestFixture.callAndParse("eclipse_web_click", Map.of("ref", ref(snapshot(), "button \"Shadow greet\"")));
		assertTrue(snapshot().contains("From the shadow"), snapshot());
		assertEquals("inside", TestFixture.callAndParse("eclipse_web_type",
				Map.of("ref", ref(snapshot(), "textbox \"Shadow name\""), "text", "inside")).get("value"));

		// without time to wait the answer says so, instead of claiming the page is still loading
		Map<String, Object> unwaited = TestFixture.callAndParse("eclipse_web_click",
				Map.of("selector", "#greet", "timeoutSeconds", Integer.valueOf(0)));
		assertEquals(Boolean.FALSE, unwaited.get("settled"));
		assertTrue(String.valueOf(unwaited.get("settleNote")).startsWith("No wait was asked for"), unwaited.toString());

		Map<String, Object> followed = TestFixture.callAndParse("eclipse_web_click",
				Map.of("ref", ref(snapshot(), "link \"Next page\"")));
		assertEquals(Boolean.TRUE, followed.get("navigated"));
		assertEquals("Second", followed.get("title"));
		assertEquals(base + "/second", followed.get("url"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void answersConfirmDialogsAndReportsThem() throws Exception {
		open("/");
		String ask = ref(snapshot(), "button \"Ask\"");
		Map<String, Object> dismissed = TestFixture.callAndParse("eclipse_web_click", Map.of("ref", ask));
		Map<String, Object> dialog = ((List<Map<String, Object>>) dismissed.get("dialogs")).get(0);
		assertEquals("confirm", dialog.get("type"));
		assertEquals("Sure?", dialog.get("message"));
		assertEquals("dismissed", dialog.get("answered"));
		assertTrue(snapshot().contains("text: \"no\""), snapshot());

		Map<String, Object> accepted = TestFixture.callAndParse("eclipse_web_click",
				Map.of("ref", ref(snapshot(), "button \"Ask\""), "acceptDialogs", Boolean.TRUE));
		assertEquals("accepted", ((List<Map<String, Object>>) accepted.get("dialogs")).get(0).get("answered"));
		assertTrue(snapshot().contains("text: \"yes\""), snapshot());
	}

	@Test
	void reportsDialogsRaisedDuringARefusedCall() throws Exception {
		open("/");
		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#later", "timeoutSeconds", Integer.valueOf(0)));
		Thread.sleep(1_500);
		McpToolResult refused = TestFixture.call("eclipse_web_click", Map.of("selector", "#off"));
		TestFixture.assertRefused(refused, "disabled");
		assertTrue(refused.text().contains("late"), refused.text());
		assertFalse(TestFixture.callAndParse("eclipse_web_snapshot", Map.of()).containsKey("dialogs"),
				"already reported with the refusal");
	}

	@Test
	void namesAMacBundleWithoutAnExecutable() throws Exception {
		Path bundle = Files.createTempDirectory("mcp-web-bundle-").resolve("Fake.app");
		Files.createDirectories(bundle.resolve("Contents"));
		Files.writeString(bundle.resolve("Contents/Info.plist"),
				"<plist><dict><key>CFBundleExecutable</key><string>Fake</string></dict></plist>");
		TestFixture.assertRefused(
				TestFixture.call("eclipse_web_open", Map.of("url", base + "/", "browserPath", bundle.toString())),
				"Fake.app has no executable");
	}

	@Test
	void keepsRefsAcrossSnapshotsAndRefusesOnesWhoseElementWentAway() throws Exception {
		open("/");
		String first = snapshot();
		String greet = ref(first, "button \"Greet\"");
		String ask = ref(first, "button \"Ask\"");
		String second = snapshot();
		assertEquals(greet, ref(second, "button \"Greet\""));
		TestFixture.callAndParse("eclipse_web_snapshot", Map.of("selector", "#out"));
		assertFalse(TestFixture.call("eclipse_web_click", Map.of("ref", ask)).isError(),
				"a snapshot of part of the page keeps the other refs");
		String remove = ref(snapshot(), "button \"Remove me\"");
		TestFixture.callAndParse("eclipse_web_click", Map.of("ref", remove));
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("ref", remove)), "removed");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#color", "text", "")),
				"cannot be emptied");

		open("/second");
		String covered = ref(snapshot(), "button \"Under\"");
		assertFalse(List.of(greet, ask, remove).contains(covered), "a new document must not reuse refs: " + covered);
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("ref", greet)), "take a new snapshot");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#covered", "text", "", "force", Boolean.TRUE)),
				"does not take text");
	}

	@Test
	void refusesACoveredElementAndStaleRefs() throws Exception {
		open("/");
		String greet = ref(snapshot(), "button \"Greet\"");
		open("/second");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("ref", greet)), "take a new snapshot");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#covered")), "covered by div#modal");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_type", Map.of("selector", "#covered", "text", "x")),
				"covered by div#modal");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#missing")), "No element matches");
	}

	@Test
	void capturesTheViewportTheFullPageAndAnElement() throws Exception {
		open("/");
		McpToolResult viewport = TestFixture.call("eclipse_web_screenshot", Map.of());
		assertFalse(viewport.isError(), viewport.text());
		assertEquals(1, viewport.images().size());
		byte[] png = viewport.images().get(0).data();
		assertEquals((byte) 0x89, png[0]);
		assertEquals('P', png[1]);
		assertEquals(Long.valueOf(1280), Long.valueOf(((Number) TestFixture.parse(viewport.text()).get("width")).longValue()));

		McpToolResult element = TestFixture.call("eclipse_web_screenshot", Map.of("selector", "#greet"));
		assertFalse(element.isError(), element.text());
		Map<String, Object> answer = TestFixture.parse(element.text());
		assertEquals("button", answer.get("element"));
		assertTrue(((Number) answer.get("width")).intValue() < 200, element.text());

		McpToolResult full = TestFixture.call("eclipse_web_screenshot", Map.of("fullPage", Boolean.TRUE));
		assertFalse(full.isError(), full.text());
		assertEquals(1, full.images().size());
	}

	@Test
	void hidesAFixedHeaderWhileCapturingAnElementThatReachesUnderIt() throws Exception {
		open("/sticky");
		McpToolResult element = TestFixture.call("eclipse_web_screenshot", Map.of("selector", "#tall"));
		assertFalse(element.isError(), element.text());
		assertEquals(1L, ((Number) TestFixture.parse(element.text()).get("hiddenOverlays")).longValue(), element.text());
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(element.images().get(0).data()));
		// the top row is the blue section, not the red header painted over it
		assertEquals(0x0000ff, image.getRGB(image.getWidth() / 2, 5) & 0xffffff);
		assertTrue(snapshot().contains("Site header"), "The header stays hidden after the capture");
	}

	@Test
	void reachesAMenuInAShadowRootInsideAButton() throws Exception {
		open("/panes");
		assertTrue(snapshot().contains("button \"More Actions...\""), snapshot());
		TestFixture.callAndParse("eclipse_web_click", Map.of("role", "button", "name", "More Actions...", "selector", ".pane-header"));
		String opened = snapshot();
		assertTrue(opened.contains("menuitemcheckbox \"View as Tree\" [checked]"), opened);
		assertTrue(opened.contains("menuitem \"Pull\""), opened);
		assertTrue(String.valueOf(TestFixture.callAndParse("eclipse_web_snapshot", Map.of("selector", ".context-view")).get("snapshot"))
				.contains("menuitem \"Pull\""));
		assertEquals(Boolean.TRUE, waitFor(Map.of("selector", ".context-view", "text", "Pull")).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("selector", ".pane-header", "text", "Pull")).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("role", "menuitem", "name", "Pull")).get("met"));
		assertEquals("a", TestFixture.callAndParse("eclipse_web_click", Map.of("selector", ".context-view #pull")).get("clicked"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("role", "menuitem", "gone", Boolean.TRUE)).get("met"));
		assertTrue(snapshot().contains("Pulled"), snapshot());
	}

	@Test
	void scrollsOnlyWhatAPersonCanScroll() throws Exception {
		open("/shifting");
		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#float"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Floated")).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Clip at 0,0")).get("met"), "a container that only clips was scrolled");
		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#deep"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Deep")).get("met"));
		// out of reach for a person, but a page that scrolls by script hides it the same way
		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#below"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("selector", "#out", "text", "Below")).get("met"));
	}

	@Test
	void followsAnElementThatMovesAndReportsAMissedClick() throws Exception {
		open("/shifting");
		Map<String, Object> caught = TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#shy"));
		assertEquals(null, caught.get("missed"), caught.toString());
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Caught")).get("met"));
		Map<String, Object> swapped = TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#swap"));
		assertEquals(null, swapped.get("missed"), "it did take the press: " + swapped);
		assertEquals(Boolean.FALSE, swapped.get("clickCompleted"), swapped.toString());
	}

	@Test
	void anElementDrawnAnewUnderThePointerIsLookedUpAgain() throws Exception {
		open("/redrawn");
		Map<String, Object> clicked = TestFixture.callAndParse("eclipse_web_click",
				Map.of("role", "button", "name", "Trust"));
		assertEquals(Integer.valueOf(1), clicked.get("redrawn"), clicked.toString());
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "took once")).get("met"));

		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "#always button")),
				"nothing was pressed");
	}

	@Test
	void aKeyThatClosesThePageIsAnsweredAtOnce() throws Exception {
		endpoint = String.valueOf(((Map<?, ?>) open("/redrawn").get("browser")).get("endpoint"));
		long start = System.nanoTime();
		Map<String, Object> pressed = TestFixture.callAndParse("eclipse_web_press", Map.of("keys", "F4"));
		assertTrue(pressed.get("pageGone") instanceof String, pressed.toString());
		assertEquals(Integer.valueOf(1), pressed.get("pressed"), pressed.toString());
		assertTrue(System.nanoTime() - start < 10_000_000_000L, "took too long: " + pressed);
	}

	@Test
	void aFrameOfAnotherSiteDoesNotKeepThePageFromSettling() throws Exception {
		assertEquals(Boolean.TRUE, open("/frames").get("settled"));
	}

	@Test
	void textArrivesAfterAShortcutThatMovedTheFocusAway() throws Exception {
		open("/frames");
		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#term"));
		TestFixture.callAndParse("eclipse_web_press", Map.of("keys", "F2"));
		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#term"));
		TestFixture.callAndParse("eclipse_web_press", Map.of("text", "echo"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "got echo")).get("met"));
	}

	@Test
	void selectAllReplacesTheContentOnEveryPlatform() throws Exception {
		open("/frames");
		TestFixture.callAndParse("eclipse_web_type", Map.of("selector", "#other", "text", "first"));
		TestFixture.callAndParse("eclipse_web_press", Map.of("keys", "Mod+A", "text", "second"));
		Map<String, Object> typed = TestFixture.callAndParse("eclipse_web_type",
				Map.of("selector", "#other", "text", "!", "clear", Boolean.FALSE));
		assertEquals("second!", typed.get("value"), typed.toString());
	}

	@Test
	void hoversAndRightClicks() throws Exception {
		open("/panes");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("role", "button", "name", "Stage")), "No visible");
		Map<String, Object> hovered = TestFixture.callAndParse("eclipse_web_click", Map.of("selector", ".row", "button", "none"));
		assertEquals("div", hovered.get("hovered"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("role", "button", "name", "Stage")).get("met"));
		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", ".row", "button", "right"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Menu, button 2")).get("met"));
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", ".row", "button", "middle")), "left, right or none");
	}

	@Test
	void writesACaptureToTheFileAskedFor() throws Exception {
		open("/");
		Path directory = Files.createTempDirectory("mcp-web-shot-");
		Path file = directory.resolve("greet.png");
		try {
			McpToolResult result = TestFixture.call("eclipse_web_screenshot", Map.of("selector", "#greet", "outputPath", file.toString()));
			assertFalse(result.isError(), result.text());
			assertEquals(file.toString(), TestFixture.parse(result.text()).get("path"));
			assertTrue(result.images().isEmpty(), "the file replaces the attached image");
			assertTrue(ImageIO.read(file.toFile()).getWidth() > 10);
			TestFixture.assertRefused(TestFixture.call("eclipse_web_screenshot", Map.of("outputPath", "greet.png")), "absolute");
			TestFixture.assertRefused(TestFixture.call("eclipse_web_screenshot",
					Map.of("outputPath", directory.resolve("missing/greet.png").toString())), "Could not write");
		} finally {
			Files.deleteIfExists(file);
			Files.deleteIfExists(directory);
		}
	}

	@Test
	void namesWhatAnUnsettledPageWaitsFor() throws Exception {
		open("/");
		Map<String, Object> click = TestFixture.callAndParse("eclipse_web_click",
				Map.of("selector", "#hold", "timeoutSeconds", Integer.valueOf(1)));
		assertEquals(Boolean.FALSE, click.get("settled"), click.toString());
		assertEquals(List.of(base + "/hold"), click.get("pendingUrls"));
	}

	@Test
	void addressesAnElementByRoleAndName() throws Exception {
		open("/");
		assertEquals("button", TestFixture.callAndParse("eclipse_web_click", Map.of("role", "button", "name", "Greet")).get("clicked"));
		assertTrue(snapshot().contains("Hello old"), snapshot());
		TestFixture.callAndParse("eclipse_web_click", Map.of("role", "button", "name", "Shadow greet"));
		assertTrue(snapshot().contains("From the shadow"), snapshot());
		assertEquals("Ada", TestFixture.callAndParse("eclipse_web_type",
				Map.of("role", "textbox", "name", "Name", "text", "Ada")).get("value"));

		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("role", "button", "name", "Stage")),
				"2 visible elements");
		TestFixture.callAndParse("eclipse_web_click", Map.of("role", "button", "name", "Stage", "selector", "#right"));
		assertTrue(snapshot().contains("text: \"Right\"") || snapshot().contains("\"Right\""), snapshot());

		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("role", "button", "name", "Gree")), "\"Greet\"");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("role", "button", "name", "Invisible")), "No visible");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("name", "Greet")), "role together with name");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of()), "role and name");
		assertFalse(TestFixture.call("eclipse_web_screenshot", Map.of("role", "button", "name", "Greet")).isError());
	}

	@Test
	void waitsUntilThePageShowsOrLosesSomething() throws Exception {
		open("/");
		Map<String, Object> notYet = waitFor(Map.of("selector", "#ready", "timeoutSeconds", Integer.valueOf(0)));
		assertEquals(Boolean.FALSE, notYet.get("met"));
		assertTrue(String.valueOf(notYet.get("seen")).contains("hidden"), notYet.toString());

		TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#load", "timeoutSeconds", Integer.valueOf(0)));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Loaded 3 items")).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("selector", "#ready", "text", "3 items")).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Working", "gone", Boolean.TRUE)).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("selector", "#busy", "gone", Boolean.TRUE)).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("text", "Shadow greet")).get("met"), "text in a shadow root");

		Map<String, Object> other = waitFor(Map.of("selector", "#ready", "text", "4 items", "timeoutSeconds", Integer.valueOf(1)));
		assertEquals(Boolean.FALSE, other.get("met"));
		assertTrue(String.valueOf(other.get("seen")).contains("Loaded 3 items"), other.toString());
		assertEquals(Boolean.FALSE, waitFor(Map.of("role", "button", "name", "Greet", "gone", Boolean.TRUE, "timeoutSeconds", Integer.valueOf(0))).get("met"));
		assertEquals(Boolean.TRUE, waitFor(Map.of("role", "button", "name", "Stage")).get("met"), "several matches are fine for a wait");

		TestFixture.assertRefused(TestFixture.call("eclipse_web_wait_for", Map.of("selector", "a[")), "not a valid CSS selector");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_wait_for", Map.of("gone", Boolean.TRUE)), "Pass selector");
	}

	private static Map<String, Object> waitFor(Map<String, Object> condition) throws Exception {
		return TestFixture.callAndParse("eclipse_web_wait_for", condition);
	}

	@Test
	void waitsForAPanelToFadeInBeforeAnswering() throws Exception {
		open("/fade");
		Map<String, Object> click = TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#show"));
		assertEquals(Boolean.TRUE, click.get("settled"), click.toString());
		McpToolResult panel = TestFixture.call("eclipse_web_screenshot", Map.of("selector", "#panel"));
		assertFalse(panel.isError(), panel.text());
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(panel.images().get(0).data()));
		assertEquals(0xff0000, image.getRGB(100, 100) & 0xffffff, "The panel was captured while still fading in");
		// a fade driven by a script, as jQuery's fadeIn is, which document.getAnimations() does not list
		McpToolResult scripted = TestFixture.call("eclipse_web_screenshot", Map.of("selector", "#scripted"));
		BufferedImage green = ImageIO.read(new ByteArrayInputStream(scripted.images().get(0).data()));
		assertEquals(0x00ff00, green.getRGB(100, 100) & 0xffffff, "The scripted fade was captured halfway");
	}

	@Test
	void answersInTimeWhileTheServerHoldsItsResponse() throws Exception {
		open("/");
		long started = System.nanoTime();
		McpToolResult result = TestFixture.call("eclipse_web_open", Map.of("url", base + "/slow", "timeoutSeconds", 2));
		long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started);
		assertFalse(result.isError(), result.text());
		Map<String, Object> answer = TestFixture.parse(result.text());
		assertEquals(Boolean.TRUE, answer.get("navigationPending"), result.text());
		assertEquals(Boolean.FALSE, answer.get("settled"), result.text());
		assertTrue(seconds < 8, "Took " + seconds + " s for a 2 s timeout");
		// the held navigation is overtaken before the server answers, so its request never finishes
		Map<String, Object> next = open("/second");
		RELEASE_SLOW.countDown();
		assertEquals("Second", next.get("title"));
		assertEquals(Boolean.TRUE, next.get("settled"), next.toString());
	}

	@Test
	void refusesWithoutAPageAndRejectsOddUrls() throws Exception {
		TestFixture.call("eclipse_web_close", Map.of());
		TestFixture.assertRefused(TestFixture.call("eclipse_web_snapshot", Map.of()), "eclipse_web_open");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_click", Map.of("selector", "a")), "eclipse_web_open");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_open", Map.of("url", "javascript:alert(1)")), "absolute");
		TestFixture.assertRefused(TestFixture.call("eclipse_web_open", Map.of("url", "mailto:someone@example.com")),
				"absolute");
		TestFixture.assertRefused(
				TestFixture.call("eclipse_web_open", Map.of("url", base + "/", "connectUrl", "ftp://localhost:9222")),
				"DevTools endpoint");
		assertEquals(Boolean.FALSE, TestFixture.callAndParse("eclipse_web_close", Map.of()).get("closed"));
	}

	@Test
	void opensALocalFileWrittenWithOneSlash() throws Exception {
		Path local = Files.createTempFile("mcp-web-local-", ".html");
		try {
			Files.writeString(local, "<html><head><title>Local page</title></head><body>here</body></html>");
			// file:/path, the spelling java.net.URI prints, as well as file:///path
			assertEquals("Local page", openUrl("file:" + local.toAbsolutePath()).get("title"));
		} finally {
			Files.deleteIfExists(local);
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void opensATabInABrowserThatIsAlreadyRunningAndLeavesItRunning() throws Exception {
		Path executable = Stream.of(String.valueOf(System.getenv("PATH")).split(File.pathSeparator))
				.flatMap(dir -> Stream.of("google-chrome", "chromium", "chromium-browser").map(name -> Path.of(dir, name)))
				.filter(Files::isExecutable).findFirst().orElse(null);
		Assumptions.assumeTrue(executable != null, "No Chrome or Chromium on PATH");
		TestFixture.call("eclipse_web_close", Map.of());
		Path profile = Files.createTempDirectory("mcp-web-test-");
		Process browser = new ProcessBuilder(executable.toString(), "--headless=new", "--no-sandbox",
				"--remote-debugging-port=0", "--user-data-dir=" + profile, "about:blank").redirectErrorStream(true)
				.redirectOutput(profile.resolve("log").toFile()).start();
		try {
			Path portFile = profile.resolve("DevToolsActivePort");
			// the port and then the browser's path, as WebBrowser.awaitPort waits for
			for (int i = 0; i < 200 && !(Files.isRegularFile(portFile) && Files.readAllLines(portFile).size() >= 2); i++) {
				Thread.sleep(50);
			}
			Assumptions.assumeTrue(Files.isRegularFile(portFile) && Files.readAllLines(portFile).size() >= 2,
					"The browser did not start here: " + (Files.exists(profile.resolve("log")) ? Files.readString(profile.resolve("log")) : ""));
			String endpoint = "http://127.0.0.1:" + Files.readAllLines(portFile).get(0).trim();
			Map<String, Object> opened = TestFixture.callAndParse("eclipse_web_open",
					Map.of("url", base + "/", "connectUrl", endpoint + "/"));
			assertEquals("Greeter", opened.get("title"));
			assertEquals("connected", ((Map<String, Object>) opened.get("browser")).get("mode"));
			assertTrue(snapshot().contains("button \"Greet\""));
			Map<String, Object> again = TestFixture.callAndParse("eclipse_web_open", Map.of("url", base + "/second"));
			assertEquals("connected", ((Map<String, Object>) again.get("browser")).get("mode"),
					"a later open without connectUrl keeps the connected tab");
			assertEquals("connected", ((Map<String, Object>) TestFixture.callAndParse("eclipse_web_open",
					Map.of("url", base + "/", "headless", Boolean.TRUE)).get("browser")).get("mode"),
					"headless, even the default true, does not close the user's tab");
			assertEquals(Boolean.TRUE, TestFixture.callAndParse("eclipse_web_close", Map.of()).get("closed"));
			assertTrue(browser.isAlive(), "closing the tab must leave the user's browser running");
		} finally {
			browser.destroyForcibly().waitFor();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void attachesToAnOpenPageWithoutLoadingOrClosingIt() throws Exception {
		Path executable = Stream.of(String.valueOf(System.getenv("PATH")).split(File.pathSeparator))
				.flatMap(dir -> Stream.of("google-chrome", "chromium", "chromium-browser").map(name -> Path.of(dir, name)))
				.filter(Files::isExecutable).findFirst().orElse(null);
		Assumptions.assumeTrue(executable != null, "No Chrome or Chromium on PATH");
		TestFixture.call("eclipse_web_close", Map.of());
		Path profile = Files.createTempDirectory("mcp-web-test-");
		// the page is open before anything attaches, as a VS Code window is
		Process browser = new ProcessBuilder(executable.toString(), "--headless=new", "--no-sandbox",
				"--remote-debugging-port=0", "--user-data-dir=" + profile, base + "/").redirectErrorStream(true)
				.redirectOutput(profile.resolve("log").toFile()).start();
		try {
			Path portFile = profile.resolve("DevToolsActivePort");
			for (int i = 0; i < 200 && !(Files.isRegularFile(portFile) && Files.readAllLines(portFile).size() >= 2); i++) {
				Thread.sleep(50);
			}
			Assumptions.assumeTrue(Files.isRegularFile(portFile) && Files.readAllLines(portFile).size() >= 2,
					"The browser did not start here: " + (Files.exists(profile.resolve("log")) ? Files.readString(profile.resolve("log")) : ""));
			String endpoint = "http://127.0.0.1:" + Files.readAllLines(portFile).get(0).trim();
			Map<String, Object> attached = null;
			for (int i = 0; i < 50 && attached == null; i++) {
				McpToolResult result = TestFixture.call("eclipse_web_attach", Map.of("connectUrl", endpoint, "target", "greeter"));
				if (!result.isError()) {
					attached = TestFixture.parse(result.text());
				} else {
					// the page may still be loading its title
					Thread.sleep(100);
				}
			}
			assertTrue(attached != null, "attaching to the open page");
			assertEquals("Greeter", attached.get("title"));
			assertEquals("attached", ((Map<String, Object>) attached.get("browser")).get("mode"));
			TestFixture.assertRefused(TestFixture.call("eclipse_web_attach", Map.of("connectUrl", endpoint, "target", "no such page")),
					"\"title\":\"Greeter\"");
			TestFixture.call("eclipse_web_click", Map.of("selector", "#name"));
			// the keys first, which delete the old value, then the text, then Enter submits the form
			Map<String, Object> pressed = TestFixture.callAndParse("eclipse_web_press",
					Map.of("keys", "Backspace Backspace Backspace", "text", "Grace", "submit", Boolean.TRUE));
			assertEquals(Integer.valueOf(4), Integer.valueOf(((Number) pressed.get("pressed")).intValue()), pressed.toString());
			assertEquals("input#name", pressed.get("focused"));
			assertTrue(snapshot().contains("Submitted Grace"), snapshot());
			TestFixture.assertRefused(TestFixture.call("eclipse_web_press", Map.of("keys", "Hyper+X")), "modifier");
			assertEquals(Boolean.TRUE, TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#hold")).get("settled"),
					"a request that stays open holds an attached page only briefly");
			long clickStarted = System.nanoTime();
			assertEquals(Boolean.TRUE, TestFixture.callAndParse("eclipse_web_click", Map.of("selector", "#greet")).get("settled"));
			long clickMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - clickStarted);
			assertTrue(clickMillis < 1_900, "A request made before the click held it for " + clickMillis + " ms");
			assertEquals(Boolean.TRUE, TestFixture.callAndParse("eclipse_web_close", Map.of()).get("closed"));
			String pages = new String(java.net.URI.create(endpoint + "/json/list").toURL().openStream().readAllBytes(),
					StandardCharsets.UTF_8);
			assertTrue(pages.contains("Greeter"), "letting go must leave the page open: " + pages);
		} finally {
			browser.destroyForcibly().waitFor();
		}
	}
}

package com.picad.netssh

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** The remote desktop's page. Next to the throwaway SSH server of CoreTest runs a pretend VNC server, which writes down what it gets. */
class DesktopTest : Base() {
    private val args = InstrumentationRegistry.getArguments()
    private val port = args.getString("sshPort")?.toInt() ?: 0; private val user = args.getString("sshUser").orEmpty(); private val pw = args.getString("sshPassword").orEmpty()
    private val address = args.getString("sshHost") ?: "10.0.2.2"
    private lateinit var host: Host; private var ssh: SSHClient? = null
    private val m get() = Sessions.desktop.value!!; private val view get() = m.surface!!
    private val vnc = 20_000 + java.util.Random().nextInt(10_000)

    @Before fun server() {
        assumeTrue("needs the test server", port > 0)
        ssh = SSHClient(net.schmizz.sshj.DefaultConfig()).apply { addHostKeyVerifier(PromiscuousVerifier()); connect(address, port); authPassword(user, pw) }
        host = Host(id = "h", label = "Test", hostname = address, port = port, username = user, desktopPort = vnc)
        ins.runOnMainSync { Secrets.set(host.passwordAccount, pw); Secrets.set(host.desktopAccount, null); Vault.update { Snapshot(hosts = listOf(host)) } }
    }
    @After fun end() { ins.runOnMainSync { Sessions.desktop.value?.close() }; ssh?.close() }

    private fun sh(cmd: String) = ssh!!.startSession().use { s -> val c = s.exec(cmd); c.inputStream.bufferedReader().readText().also { c.join(10, TimeUnit.SECONDS) } }
    /** [logins]: how many passwords it refuses before it takes one. Null: it asks for none. */
    private fun vnc(logins: Int? = null) { val dollar = "\$"; sh("cat > /tmp/vnc-$vnc.py <<'END'\n$SERVER\nEND\nnohup python3 /tmp/vnc-$vnc.py $vnc ${logins ?: -1} > /tmp/vnc-$vnc.log 2>&1 < /dev/null & for i in 1 2 3 4 5 6 7 8 9 10; do grep -q ready /tmp/vnc-$vnc.log && break; sleep 0.3; done; echo $dollar?") }
    private fun log() = sh("cat /tmp/vnc-$vnc.log").lines().drop(1).filter { it.isNotEmpty() }
    private fun got(vararg lines: String) { var l = emptyList<String>(); try { waitFor("the desktop gets ${lines.toList()}") { l = log(); l.takeLast(lines.size) == lines.toList() } } catch (e: AssertionError) { throw AssertionError("got $l", e) } }

    private fun openDesktop() {
        open(); tap("More"); tap("Desktop")
        waitFor("the question about the host key") { shown("First time connecting") }; ready(); answer("Trust")
    }
    private fun waitOpen() = waitFor("the desktop") { m.state == DesktopModel.State.OPEN }

    /** Fingers at places in dp, one step after the other, 20 ms apart. */
    private var clock = 0L
    private fun fingers(vararg steps: List<Pair<Int, Int>>) = ins.runOnMainSync {
        val d = view.resources.displayMetrics.density; val start = SystemClock.uptimeMillis(); clock = start; var before = 0; var at = emptyList<Pair<Int, Int>>()
        fun send(action: Int, p: List<Pair<Int, Int>>) = MotionEvent.obtain(start, clock, action, p.size, Array(p.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } },
            Array(p.size) { i -> MotionEvent.PointerCoords().apply { x = p[i].first * d; y = p[i].second * d; pressure = 1f; size = 1f } }, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0).let { view.dispatchTouchEvent(it); it.recycle() }
        for (s in steps) {
            while (before < s.size) { before++; send(if (before == 1) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN or (before - 1 shl 8), s.take(before)) }
            while (before > s.size) { send(if (before == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP or (before - 1 shl 8), at.take(before)); before-- }
            if (s.isNotEmpty()) { send(MotionEvent.ACTION_MOVE, s); at = s }
            clock += 20
        }
    }
    private fun key(code: Int, meta: Int = 0) = ins.runOnMainSync { val t = SystemClock.uptimeMillis(); for (a in 0..1) view.dispatchKeyEvent(KeyEvent(t, t, a, code, 0, meta)) }
    private fun color(x: Int, y: Int): Int { rule.waitForIdle(); Thread.sleep(200); val p = IntArray(2); val d = view.resources.displayMetrics.density; ins.runOnMainSync { view.getLocationOnScreen(p) }
        return ins.uiAutomation.takeScreenshot()!!.copy(Bitmap.Config.ARGB_8888, false).getPixel(p[0] + (x * d).toInt(), p[1] + (y * d).toInt()) }

    @Test fun watchThenControl() {
        vnc(); openDesktop(); waitOpen(); assertFalse(m.control); assertTrue(shown("View only")); picture("desktop view only")
        val w = view.width / view.resources.displayMetrics.density; val h = view.height / view.resources.displayMetrics.density; val x = (w / 2).toInt(); val y = (h / 2).toInt()
        waitFor("the picture") { color(x, y) and 0xffffff == 0x2060c0 }
        fingers(listOf(x to y), emptyList()); key(KeyEvent.KEYCODE_A); ins.runOnMainSync { m.client!!.type("no") }; Thread.sleep(500); assertEquals("nothing is sent while watching", emptyList<String>(), log())
        tap("View only"); assertTrue(m.control); assertTrue(shown("In control")); assertTrue(shown("You are in control")); picture("desktop in control"); tap("You are in control", true); assertFalse(shown("Tap to click"))
        // The pointer is in the middle of the 400 x 300 desktop. A tap clicks, and the button is let go after a moment.
        fingers(listOf(x to y), emptyList()); waitFor("letting go") { log().isNotEmpty() && log().last().endsWith(" 0") }; got("P 200 150 1", "P 200 150 0")
        fingers(listOf(x to y, x + 60 to y), emptyList()); got("P 200 150 4", "P 200 150 0")
        fingers(listOf(x to y, x + 60 to y), listOf(x to y - 12, x + 60 to y - 12), listOf(x to y - 26, x + 60 to y - 26), emptyList()); got("P 200 150 16", "P 200 150 0")
        // Typing: the on-screen keyboard, a key with Ctrl held, and a hardware keyboard.
        ins.runOnMainSync { view.onCreateInputConnection(EditorInfo())!!.apply { commitText("Hé", 1); deleteSurroundingText(1, 0); finishComposingText() } }
        got("K 1 72", "K 0 72", "K 1 233", "K 0 233", "K 1 65288", "K 0 65288")
        ins.runOnMainSync { view.onCreateInputConnection(EditorInfo())!!.apply { commitText("a😀", 1); deleteSurroundingText(2, 0) } }; got("K 1 97", "K 0 97", "K 1 16905728", "K 0 16905728", "K 1 65288", "K 0 65288")   // one key for the emoji
        tap("Ctrl"); ins.runOnMainSync { m.type("c") }; got("K 1 65507", "K 1 99", "K 0 99", "K 0 65507"); assertTrue(m.armed.isEmpty())
        tap("Function and arrow keys"); tap("F5"); got("K 1 65474", "K 0 65474"); key(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON); got("K 1 65", "K 0 65"); key(KeyEvent.KEYCODE_DPAD_UP); got("K 1 65362", "K 0 65362")
        // The clipboard, both ways, only when asked.
        ins.runOnMainSync { Clip.copy("from the phone") }; tap("Clipboard"); tap("Send my clipboard to Test"); got("C from the phone")
        waitFor("the desktop's text") { m.copied == "from the desktop" }; assertEquals("from the phone", Clip.paste()); tap("Clipboard"); picture("desktop clipboard"); tap("Copy the desktop's text"); assertEquals("from the desktop", Clip.paste())
        // Leaving the app lets go of what is down.
        ins.runOnMainSync { val t = SystemClock.uptimeMillis(); view.dispatchKeyEvent(KeyEvent(t, t, 0, KeyEvent.KEYCODE_SHIFT_LEFT, 0)) }; got("K 1 65505"); leaveAndReturn { got("K 0 65505") }
        // One swipe back can be meant for the picture.
        back(); assertTrue(shown("Swipe back again to close the desktop")); assertEquals(DesktopModel.State.OPEN, m.state); picture("desktop back")
        tap("View only"); assertFalse(m.control); val n = log().size; fingers(listOf(x to y), emptyList()); Thread.sleep(400); assertEquals(n, log().size)
        fingers(listOf(x - 20 to y, x + 20 to y), listOf(x - 60 to y, x + 60 to y), emptyList()); picture("desktop zoomed")
        tap("View only"); SystemClock.sleep(3_100); back(); assertNotNull(Sessions.desktop.value); back(); assertNull(Sessions.desktop.value); assertTrue(shown("Keychain"))
    }

    @Test fun asksForTheDesktopsPassword() {
        vnc(1); openDesktop(); waitFor("the question") { shown("Password for the desktop of Test") }; assertTrue(shown("It answers on port $vnc")); picture("desktop password"); type("Password", "wrong"); answer("Connect")
        waitFor("the refusal") { shown("The desktop didn't accept that password") }; type("Password", "right"); tap("Remember it on this phone"); answer("Connect"); waitOpen(); waitFor("it is saved") { Secrets.get(host.desktopAccount) == "$vnc\nvnc\n\nright" }
        tap("Close desktop"); tap("More"); tap("Desktop"); waitOpen(); tap("Close desktop")   // no question this time
        tap("More"); tap("Edit"); tap("Forget the desktop's password"); tap("Save"); assertNull(Secrets.get(host.desktopAccount))
        tap("More"); tap("Desktop"); waitFor("the question again") { shown("Password for the desktop of Test") }; answer("Cancel"); waitFor("back to the list") { Sessions.desktop.value == null }
    }

    /** A server with a desktop that isn't shared yet: a real Xvfb and x11vnc, with a pretend sudo and apt-get. */
    @Test fun setsUpTheDesktop() {
        assumeTrue("needs Xvfb and x11vnc", sh("command -v Xvfb x11vnc").lines().count { it.isNotBlank() } == 2)
        val d = "\$"; val screen = 60 + java.util.Random().nextInt(30)
        sh("""rm -rf ~/fake ~/.netssh; mkdir -p ~/fake/bin; cd ~/fake; for f in /usr/bin/* /bin/*; do case ${d}f in */x11vnc|*/sudo|*/apt-get|*/dpkg-query) ;; *) ln -sf "${d}f" bin/;; esac; done; printf 'bash\n' > packages
cat > bin/sudo <<'END'
#!/bin/sh
[ "${d}1" = -n ] && exit 1
shift; IFS= read -r p; [ "${d}p" = server-pass ] || { echo "Sorry, try again." >&2; exit 1; }
[ -e ~/fake/denied ] && { echo "nstest is not in the sudoers file." >&2; exit 1; }
[ "${d}1" = -v ] && exit 0; exec "$d@"
END
cat > bin/apt-get <<'END'
#!/bin/sh
case "$d*" in install*) ln -s /usr/bin/x11vnc ~/fake/bin/x11vnc; printf 'x11vnc\nlibvncserver1\n' >> ~/fake/packages;; remove*) rm ~/fake/bin/x11vnc; echo bash > ~/fake/packages;; esac
END
printf '#!/bin/sh\nsed "s/^/ii  /" ~/fake/packages\n' > bin/dpkg-query; chmod +x bin/sudo bin/apt-get bin/dpkg-query
cp ~/.bashrc rc; printf 'PATH=%s/fake/bin\nexport PATH\n' ~ | cat - rc > ~/.bashrc
nohup Xvfb :$screen -screen 0 640x480x24 > /dev/null 2>&1 < /dev/null & sleep 1; DISPLAY=:$screen XDG_CURRENT_DESKTOP=XFCE nohup sleep 200 > /dev/null 2>&1 < /dev/null & echo ok""")
        try {
            openDesktop(); waitFor("the reason") { shown("NET SSH can look at what is missing") }; picture("setup start")
            // The account isn't in the group "sudo", so first NET SSH isn't sure, and then the server says no.
            tap("Check server")
            waitFor("the answer") { shown("may need more rights") }; assertTrue(shown("XFCE on display :$screen")); picture("setup unsure")
            sh("touch ~/fake/denied"); tap("Set up and connect"); waitFor("the server's password") { shown("Password for installing") }; type("Password of “$user” on Test", "server-pass"); tap("Install")
            waitFor("the refusal") { shown("This needs the server's owner") }; picture("setup not allowed"); sh("rm ~/fake/denied")
            sh("rm ~/fake/bin/id; printf '#!/bin/sh\\n[ \"$d{1}\" = -nG ] && { echo nstest sudo; exit; }; exec /usr/bin/id \"$d@\"\\n' > ~/fake/bin/id; chmod +x ~/fake/bin/id")
            tap("Check Again"); waitFor("the plan") { shown("If you agree, NET SSH will") }; picture("setup plan")
            tap("Show the commands first"); assertTrue(shown("apt-get install --no-remove -y x11vnc")); assertTrue(shown("-localhost")); picture("setup commands")
            tap("Set up and connect"); waitFor("the server's password") { shown("Password for installing") }; picture("setup password"); type("Password of “$user” on Test", "wrong"); tap("Install")
            waitFor("the refusal") { shown("didn't accept that password") }; type("Password of “$user” on Test", "server-pass"); tap("Install")
            waitFor("the end") { shown("Test is ready") }; assertTrue(shown("2 packages were added")); assertTrue(DesktopSetupMemory.has(host)); picture("setup done")
            tap("Open Desktop"); waitOpen(); assertEquals(640, m.frames.take(android.graphics.Rect())!!.width); picture("setup desktop"); tap("Close desktop")
            waitFor("x11vnc stops by itself") { "0" == sh("pgrep -u $user -cx x11vnc").trim() }
            tap("More"); tap("Desktop"); waitOpen(); tap("Close desktop")   // it is started again, without a question
            tap("More"); tap("Edit"); tap("Undo the desktop setup…"); waitFor("the question") { shown("Undo removes the 2 packages") }; picture("setup undo"); tap("Undo the Setup")
            waitFor("the server's password") { shown("Password for removing") }; type("Password of “$user” on Test", "server-pass"); tap("Remove"); waitFor("the end") { shown("The setup is gone") }; picture("setup undone")
            tap("Done"); assertFalse(shown("Undo the desktop setup")); assertEquals("", sh("ls -A ~/.netssh 2>/dev/null").trim()); assertFalse(DesktopSetupMemory.has(host))
        } finally { sh("export PATH=/usr/bin:/bin; cp ~/fake/rc ~/.bashrc; pkill -u $user -x x11vnc; pkill -u $user -x Xvfb; pkill -u $user -f '[s]leep 200'; rm -rf ~/fake ~/.netssh") }
    }

    @Test fun endsAndComesBack() {
        openDesktop(); waitFor("the reason") { shown("No desktop is shared on this server") }; assertTrue(shown("Couldn't connect")); picture("desktop nothing there")
        vnc(); tap("Close"); tap("More"); tap("Desktop"); waitOpen(); sh("pkill -f vnc-$vnc.py"); waitFor("the end") { shown("Connection lost") }; picture("desktop ended")
        vnc(); tap("Edit host"); type("Desktop port on the server", "70000"); tap("Save"); assertTrue(shown("The desktop's port must be")); tap("OK"); type("Desktop port on the server", "$vnc"); tap("Open as view only"); tap("Save")
        waitOpen(); assertTrue("the host says so now", m.control)
        // The connection breaks while the app is in the background.
        leaveAndReturn { sh("pkill -f vnc-$vnc.py"); vnc(); Thread.sleep(500) }; waitFor("a connection without a question") { m.state == DesktopModel.State.OPEN && log().isEmpty() }
    }
}

/** Shows one color, and prints pointer moves (P x y buttons), keys (K down code) and texts (C ...). Arguments: port, and how many passwords to refuse (-1: asks for none). */
private val SERVER = """
import socket, struct, sys, threading
L = threading.Lock(); refuse = int(sys.argv[2])
def say(s):
    with L: print(s, flush=True)
def serve(c):
    global refuse
    f = c.makefile("rb"); r = lambda n: f.read(n) if n else b""
    try:
        c.sendall(b"RFB 003.008\n"); r(12); t = 1 if int(sys.argv[2]) < 0 else 2; c.sendall(bytes([1, t])); r(1)
        if t == 2:
            c.sendall(bytes(16)); r(16)
            if refuse > 0: refuse -= 1; c.sendall(struct.pack(">II", 1, 2) + b"no"); c.close(); return
        c.sendall(bytes(4)); r(1); w, h = 400, 300
        c.sendall(struct.pack(">HH", w, h) + struct.pack(">BBBBHHHBBBxxx", 32, 24, 0, 1, 255, 255, 255, 16, 8, 0) + struct.pack(">I", 4) + b"Test"); shift = (16, 8, 0); big = 0; first = True
        while True:
            m = r(1)
            if not m: return
            m = m[0]
            if m == 0: p = r(19)[3:]; big = p[2]; shift = p[10:13]
            elif m == 2: r(1); n, = struct.unpack(">H", r(2)); r(4 * n)
            elif m == 3:
                if r(9)[0]: continue
                px = (0x20 << shift[0] | 0x60 << shift[1] | 0xc0 << shift[2]).to_bytes(4, "big" if big else "little")
                c.sendall(b"\0\0" + struct.pack(">HHHHHi", 1, 0, 0, w, h, 0) + px * (w * h))
                if first: first = False; c.sendall(b"\3\0\0\0" + struct.pack(">I", 16) + b"from the desktop")
            elif m == 4: d, k = struct.unpack(">BxxI", r(7)); say("K %d %d" % (d, k))
            elif m == 5: b, x, y = struct.unpack(">BHH", r(5)); say("P %d %d %d" % (x, y, b))
            elif m == 6: n, = struct.unpack(">3xi", r(7)); t = r(abs(n)); n > 0 and say("C " + t.decode("latin-1"))
            else: say("? %d" % m); return
    except (OSError, IndexError, struct.error): pass
    finally: c.close()
s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(("127.0.0.1", int(sys.argv[1]))); s.listen(); say("ready")
threading.Timer(300, lambda: __import__("os")._exit(0)).start()
while True: threading.Thread(target=serve, args=(s.accept()[0],), daemon=True).start()
""".trim()

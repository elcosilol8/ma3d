package dev.ma3d.platformjvm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class DesktopServicesTest {
    @Test
    public fun gamepadDbParsesAndFindsByPlatform() {
        val mappings = GamepadMappingDb.builtIn()
        assertEquals(3, mappings.size)
        val xbox = GamepadMappingDb.find(mappings, "030000005e0400008e02000010010000", "Linux")
        assertNotNull(xbox)
        assertTrue(xbox.isComplete(), "xbox mapping covers sticks/triggers/face: ${xbox.controlIds()}")
        assertEquals("pad.south", xbox.controlIdFor("a"))
        assertEquals("pad.left_trigger", xbox.controlIdFor("lefttrigger"))
        assertNull(GamepadMappingDb.find(mappings, "deadbeefdeadbeef", "Linux"))
        assertNull(GamepadMappingDb.parseLine("not a mapping"))
        assertTrue(GamepadMappingDb.parse("# comment\n\n").isEmpty())
    }

    @Test
    public fun gamepadPollerEdgesAxesAndHat() {
        val mapping = GamepadMappingDb.builtIn().first()
        val poller = GamepadPoller(mapping)
        val axes = FloatArray(6)
        axes[0] = 0.8f // leftx
        axes[1] = 0.05f // lefty inside deadzone
        axes[2] = 1f // lefttrigger fully pulled (rest -1 -> 1)
        axes[5] = -1f // righttrigger at rest
        val changed = poller.poll(buttonsDown = setOf(0), axes = axes, hatValue = 1)
        assertTrue(poller.isDown("pad.south"))
        assertTrue(poller.justPressed("pad.south"))
        assertTrue(poller.isDown("pad.dpad_up"))
        assertEquals(0.8f, poller.axis("pad.left_stick_x"))
        assertEquals(0f, poller.axis("pad.left_stick_y"))
        assertEquals(1f, poller.axis("pad.left_trigger"))
        assertEquals(0f, poller.axis("pad.right_trigger"))
        assertTrue("pad.south" in changed)

        poller.poll(buttonsDown = emptySet(), axes = FloatArray(6) { -1f }, hatValue = 0)
        assertTrue(poller.justReleased("pad.south"))
        assertFalse(poller.isDown("pad.dpad_up"))
        assertEquals(setOf("pad.dpad_right", "pad.dpad_down"), poller.decodeHat(2 or 4))
    }

    @Test
    public fun clipboardClassificationRoutesPastes() {
        assertEquals(
            ClipboardKind.TEXT,
            SystemClipboard.classify("hello world").kind,
        )
        assertEquals(
            ClipboardKind.FILE_LIST,
            SystemClipboard.classify("/home/user/scene.ma3d\n/home/user/tex.png").kind,
        )
        assertEquals(
            ClipboardKind.MA3D_SCENE_FRAGMENT,
            SystemClipboard.classify("""{"ma3d": {"nodes": []}}""").kind,
        )
        // Headless CI: clipboard calls must not throw.
        if (!SystemClipboard.isAvailable) {
            assertNull(SystemClipboard.readText())
            assertFalse(SystemClipboard.writeText("x"))
        }
    }

    @Test
    public fun fileDialogFiltersAndSaveNames() {
        assertTrue(FileDialogFilter.SCENE.accepts("level.MA3D"))
        assertFalse(FileDialogFilter.SCENE.accepts("texture.png"))
        assertTrue(FileDialogFilter.ALL_FILES.accepts("anything.xyz"))
        assertEquals("Ma3d Scene (*.ma3d, *.json)", FileDialogFilter.SCENE.label())
        val request =
            FileDialogRequest(
                title = "Save Scene",
                filters = listOf(FileDialogFilter.SCENE),
                defaultExtension = "ma3d",
            )
        assertEquals("level.ma3d", request.normalizeSaveName("level"))
        assertEquals("level.json", request.normalizeSaveName("level.json"))
        assertEquals(
            listOf("a.ma3d", "b.json"),
            request.visibleFiles(listOf("b.json", "c.png", "a.ma3d")),
        )
    }

    @Test
    public fun audioDeviceChoiceAndPowerPolicy() {
        val devices =
            listOf(
                AudioDeviceModel("HDMI", maxChannels = 8, sampleRates = listOf(48_000)),
                AudioDeviceModel("Headphones", isDefault = true, sampleRates = listOf(44_100, 48_000)),
            )
        assertEquals("Headphones", AudioDevices.choose(devices).name)
        assertEquals(48_000, devices[1].bestRate())
        assertEquals("Default Output", AudioDevices.choose(emptyList()).name)
        // Enumeration never throws, even without audio hardware.
        AudioDevices.list()

        val lowBattery = PowerStateParser.parse("Discharging", "15", "30000000", "15000000")
        assertTrue(lowBattery.onBattery)
        assertEquals(15, lowBattery.batteryPercent)
        assertEquals(120, lowBattery.estimatedMinutesRemaining)
        assertEquals(30, lowBattery.suggestedFpsCap())
        assertTrue(lowBattery.shouldReduceQuality())
        val plugged = PowerStateParser.parse("Charging", "80")
        assertNull(plugged.suggestedFpsCap())
        assertFalse(plugged.shouldReduceQuality())
    }

    @Test
    public fun dpiScalingSnapsToCommonSteps() {
        val scale = DpiScale(1.5f)
        assertEquals(144f, scale.dpi)
        assertEquals(150, scale.toPixels(100f))
        assertEquals(100f, scale.toDp(150))
        assertEquals(1.25f, DpiScale(1.3f).snappedUiScale())
        assertEquals(1f, DpiScale(1.05f).snappedUiScale())
        assertEquals(2f, DpiScale.fromDpi(192f).scaleFactor)
        assertTrue(DpiScale.systemDefault().scaleFactor > 0f)
    }

    @Test
    public fun windowPlacementRoundTripsAndValidatesVisibility() {
        val monitor = MonitorModel("main", 1920, 1080, isPrimary = true)
        val placement = WindowPlacementState.centered(monitor)
        assertEquals(320, placement.x)
        assertEquals(180, placement.y)
        val decoded = WindowPlacementState.decode(placement.encode())
        assertEquals(placement, decoded)
        assertTrue(placement.isVisibleOn(listOf(monitor)))
        val offScreen = placement.copy(x = 5000, y = 5000)
        assertFalse(offScreen.isVisibleOn(listOf(monitor)))
        assertNull(WindowPlacementState.decode("garbage"))
        assertNull(WindowPlacementState.decode("0,0,-5,100,0,"))
    }

    @Test
    public fun recentFilesDedupePruneAndRoundTrip() {
        val recent = RecentFiles(capacity = 3)
        recent.add("/a.ma3d")
        recent.add("/b.ma3d")
        recent.add("/a.ma3d")
        assertEquals(listOf("/a.ma3d", "/b.ma3d"), recent.list())
        recent.add("/c.ma3d")
        recent.add("/d.ma3d")
        assertEquals(listOf("/d.ma3d", "/c.ma3d", "/a.ma3d"), recent.list())
        val dropped = recent.pruneMissing { it != "/c.ma3d" }
        assertEquals(1, dropped)
        val restored = RecentFiles.decode(recent.encode(), capacity = 3)
        assertEquals(recent.list(), restored.list())
    }

    @Test
    public fun dragDropClassificationGroupsKnownKinds() {
        assertEquals(
            DragDropClassifier.DropKind.SCENE,
            DragDropClassifier.classify("level.ma3d"),
        )
        assertEquals(
            DragDropClassifier.DropKind.IMAGE_TEXTURE,
            DragDropClassifier.classify("hero.PNG"),
        )
        val grouped =
            DragDropClassifier.group(
                listOf("a.rot", "b.png", "c.unknown", "d.wav", "e.glb"),
            )
        assertEquals(4, grouped.size)
        assertEquals(listOf("a.rot"), grouped[DragDropClassifier.DropKind.ROTLANG_SOURCE])
    }
}

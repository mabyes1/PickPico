package com.mcpocket.poc;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import java.io.InputStream;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** Renders every lantern expression with real pixels; the sheet lands in build/lantern-preview. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LanternOrbRenderTest {
    private static final String[] MODES = {PicoOrbState.READY, PicoOrbState.RUNNING, PicoOrbState.CONNECTING,
            PicoOrbState.HUMAN_HELP, PicoOrbState.BLOCKED, PicoOrbState.CONNECTION_ATTENTION, PicoOrbState.COMPLETED};

    @Test public void lanternRendersVisiblePixelsInEveryMode() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        PickPicoTheme.State theme = new PickPicoTheme.State(true, 0xff5e6d77, 0xff435059,
                PickPicoTheme.DEFAULT_GLASS_OPACITY, PickPicoTheme.DEFAULT_HIGHLIGHT,
                PickPicoTheme.DEFAULT_BACKGROUND_INTENSITY, PickPicoTheme.ORB_LANTERN);
        int cell = 360;
        Bitmap sheet = Bitmap.createBitmap(cell * 4, cell * 2, Bitmap.Config.ARGB_8888);
        Canvas sheetCanvas = new Canvas(sheet);
        sheetCanvas.drawColor(Color.rgb(44, 40, 48));
        for (int i = 0; i < MODES.length; i++) {
            Bitmap frame = render(app, theme, MODES[i], cell);
            int center = frame.getPixel(cell / 2, cell / 2);
            assertTrue(MODES[i] + " should paint the lantern body", Color.alpha(center) > 200);
            sheetCanvas.drawBitmap(frame, (i % 4) * cell, (i / 4) * cell, null);
        }
        // Small sizes as used by the top-bar logo and the floating ball.
        sheetCanvas.drawBitmap(render(app, theme, PicoOrbState.READY, 76), 3 * cell + 40, cell + 60, null);
        sheetCanvas.drawBitmap(render(app, theme, PicoOrbState.READY, 168), 3 * cell + 150, cell + 150, null);

        File out = new File("build/lantern-preview/sheet.png");
        out.getParentFile().mkdirs();
        try (FileOutputStream stream = new FileOutputStream(out)) {
            sheet.compress(Bitmap.CompressFormat.PNG, 100, stream);
        }
        Bitmap hero = render(app, theme, PicoOrbState.READY, 600);
        try (FileOutputStream stream = new FileOutputStream("build/lantern-preview/ready.png")) {
            hero.compress(Bitmap.CompressFormat.PNG, 100, stream);
        }
        // Optional local baseline, captured before editing the production renderer.
        File baseline = new File("build/lantern-redesign/before.png");
        if (baseline.isFile()) {
            Bitmap before = BitmapFactory.decodeFile(baseline.getPath());
            Bitmap comparison = Bitmap.createBitmap(1200, 660, Bitmap.Config.ARGB_8888);
            Canvas compare = new Canvas(comparison);
            compare.drawColor(Color.rgb(44, 40, 48));
            Paint label = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            label.setColor(PickPicoTheme.MUTED);
            label.setTextSize(22f);
            compare.drawText("BEFORE", 48f, 48f, label);
            compare.drawText("AFTER / GENERATED PNG", 648f, 48f, label);
            compare.drawBitmap(before, new Rect(0, 0, cell, cell), new Rect(0, 60, 600, 660), label);
            compare.drawBitmap(hero, 600f, 60f, null);
            try (FileOutputStream stream = new FileOutputStream("build/lantern-preview/comparison.png")) {
                comparison.compress(Bitmap.CompressFormat.PNG, 100, stream);
            }
        }
    }

    @Test public void generatedArtworkHasRealTransparencyAndCompleteBody() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        try (InputStream input = app.getAssets().open("lantern/lantern-ready.png")) {
            Bitmap artwork = BitmapFactory.decodeStream(input);
            assertNotNull(artwork);
            assertTrue(artwork.hasAlpha());
            int w = artwork.getWidth(), h = artwork.getHeight();
            assertTrue(w >= 600 && h >= 600);
            for (int x : new int[]{0, w - 1}) {
                for (int y : new int[]{0, h - 1}) {
                    assertEquals("The PNG must not paint an opaque background", 0, Color.alpha(artwork.getPixel(x, y)));
                }
            }
            assertTrue("The lantern body must be present", Color.alpha(artwork.getPixel(w / 2, h / 2)) > 240);
        }
    }

    private static Bitmap render(Application app, PickPicoTheme.State theme, String mode, int size) {
        PulseOrbView orb = new PulseOrbView(app, theme);
        orb.setMode(mode);
        orb.measure(View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY));
        orb.layout(0, 0, size, size);
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        // Leave the backing transparent so the body assertion cannot pass on background pixels.
        orb.draw(canvas);
        return bitmap;
    }
}

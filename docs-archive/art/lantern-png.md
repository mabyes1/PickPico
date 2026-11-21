# PickPico lantern PNG

The warm orange generated lantern was accepted in chat on 2026-10-22. The rejected pale Canvas treatment was removed. The original procedural lantern remains only as an asset-load fallback.

Production asset: `app/src/main/assets/lantern/lantern-ready.png`.
Generator: built-in image_gen; actual RGBA alpha transparency was requested and verified. Original output was copied without raster edits. Size: 1254 x 1254. The static PNG contains the approved smile; motion, mist, semantic halo, blocked alert rings and completion ripple are rendered by PulseOrbView. The bitmap is shared across home, top logo and overlay, decoded once per process. The PNG does not animate its eyes/mouth.

Art direction used for the first generation: reimagine the existing orange paper lantern as a refined 3D illustrated app mascot; preserve the recognisable round orange body, friendly small face, dark fittings and short silk tassel; tactile translucent rice-paper fibres, delicate horizontal accordion pleats, warm honey light from within, nuanced orange edges, restrained bronze/graphite fittings. Transparent background; no mockup, text, smoke, extra objects, or baked-in checkerboard. The earlier original Canvas contact sheet was supplied as a visual reference.

Final composition-edit prompt (verbatim):

> Edit this single transparent PNG app-mascot asset. Preserve exactly the orange glowing paper lantern character, friendly face, tactile rice-paper material, warm lighting, bronze fittings and silk tassel. The ONE required change is composition for production use: show the entire lantern including a SHORT complete suspension cord with its finished upper tip visible, and entire bottom tassel, all comfortably INSIDE the square canvas. Scale the complete subject down to occupy roughly 78 percent of canvas height, centered, with at least 10 percent fully transparent empty margin above the top cord tip and below the tassel. The cord should be short, not extend to the image edge or off screen. Keep the subject fully intact. Background must be actual alpha transparency, no black/white/checkerboard background baked in, no floor shadow, no surrounding scene or mist, no text or duplicate lanterns. Do not change the design or expression or colours. Maintain crisp, clean cutout edges and high-quality material detail.

Validation: 20 focused unit/render tests passed, including a real-alpha check on the generated asset. Native Canvas renders cover seven semantic modes and small logo/overlay sizes. AGSL mist and physical animation require on-device inspection.

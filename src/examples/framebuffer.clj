(ns examples.framebuffer
  "A framebuffer demo: clodin fills a native buffer of packed RGB pixels and
  Clojure blits that buffer into a Swing window.

  The framebuffer is one contiguous MemorySegment owned by a shared arena.
  Every pixel is one :i32 in 0x00RRGGBB form, so a color is packed with plain
  integer arithmetic: (rgb 255 0 0) is red. The animation is an interference
  pattern of three sine waves computed with sin from libm. The native
  procedure fill-framebuffer writes every pixel through a typed [:i32 :*]
  pointer, so the pixels are never copied out of native memory while they
  are computed.

  The window side is Java2D. The framebuffer keeps a heap int[] together with
  a BufferedImage that wraps it, so blit! copies the native pixels into the
  image with one MemorySegment/copy and no per-pixel work. The panel then
  paints that image scaled up to the panel with nearest-neighbour
  interpolation, which is what makes the individual pixels visible. A Swing
  timer renders and repaints at the given frames per second.

  The arena is shared rather than confined because the framebuffer is
  allocated on the calling thread and filled in the timer callback on the
  event dispatch thread.

  Run it from a REPL:

    (examples.framebuffer/show)

  or from the command line:

    clojure -M:dev -m examples.framebuffer"
  (:require [clodin.compiler :refer [defproc defproc- extern macro evaluate]]
            [clojure.test :refer [deftest is testing]])
  (:import (java.awt Dimension Graphics2D RenderingHints)
           (java.awt.event ActionListener WindowAdapter)
           (java.awt.image BufferedImage DataBufferInt DirectColorModel Raster)
           (java.lang.foreign Arena MemorySegment ValueLayout)
           (javax.swing JFrame JPanel SwingUtilities Timer)))

;;; ---------------------------------------------------------------------------
;;; Native pixel writing
;;; ---------------------------------------------------------------------------

;; for-index is a clodin macro, so it runs while a procedure body is
;; elaborated and produces the let/while/set scaffold the loops below would
;; otherwise repeat. The end is bound once, so the bound expression is
;; evaluated once even though the condition is tested every iteration.
(macro for-index [index-name start end & body]
  (let [end-name (gensym "end")]
    `(let [~end-name ~end
           ~index-name :i64 ~start]
       (while (< ~index-name ~end-name)
         ~@body
         (set ~index-name (+ ~index-name 1))))))

;; sin comes from libm. The JIT resolves host symbols, so declaring it is
;; enough; nothing has to be linked and the wave runs in native code.
(extern sin [:f64] :f64)

;; A 0x00RRGGBB pixel value from three channels in 0..255. Shifting a channel
;; into place is a multiplication here, because clodin has no shift or bitwise
;; operators yet.
(defproc- rgb [red :i32 green :i32 blue :i32] :i32
  (+ (* red 65536) (* green 256) blue))

;; One color channel on the sine wave: the angle and the phase are added in
;; radians and the -1..1 result is mapped onto 1..255, so a channel can never
;; be negative or wrap around when it is packed.
(defproc- sine-channel [angle :f64 phase :f64] :i32
  (cast (+ 128.0 (* 127.0 (sin (+ angle phase)))) :i32))

;; One pixel of the animation: a red wave along x, a green wave along y and a
;; blue wave along the diagonal, the three phases evenly spread so the colors
;; mix. The angle counts full turns across the width or height, so the pattern
;; stays the same shape at every framebuffer size.
(defproc- pixel-color [x :i32 y :i32 width :i32 height :i32 phase :f64] :i32
  (let [full-turn 6.283185307179586
        horizontal (* full-turn (/ (to-float x) (to-float width)))
        vertical (* full-turn (/ (to-float y) (to-float height)))]
    (rgb (sine-channel horizontal phase)
         (sine-channel vertical (+ phase 2.0943951023931953))
         (sine-channel (+ horizontal vertical) (+ phase 4.1887902047863905)))))

;; Writes one solid color into a rectangle of the framebuffer. The row and
;; column loops are in pixel coordinates, so the address is
;; (top + row) * width + (left + column).
(defproc- fill-rectangle [pixels [:i32 :*] width :i64 left :i64 top :i64 rectangle-width :i64 rectangle-height :i64 color :i32]
  (for-index row 0 rectangle-height
             (for-index column 0 rectangle-width
                        (buffer-set pixels (+ (* (+ top row) width) (+ left column)) color))))

;; Draws the eight colors of the RGB cube in a strip along the bottom edge,
;; each one eighth of the framebuffer wide, so every packed value can be
;; checked by eye against the color it should be.
(defproc- draw-color-swatches [pixels [:i32 :*] width :i64 height :i64]
  (let [swatch-width (/ width 8)
        swatch-height (/ height 8)
        top (- height swatch-height)]
    (fill-rectangle pixels width 0 top swatch-width swatch-height (rgb 255 0 0))
    (fill-rectangle pixels width swatch-width top swatch-width swatch-height (rgb 0 255 0))
    (fill-rectangle pixels width (* 2 swatch-width) top swatch-width swatch-height (rgb 0 0 255))
    (fill-rectangle pixels width (* 3 swatch-width) top swatch-width swatch-height (rgb 255 255 0))
    (fill-rectangle pixels width (* 4 swatch-width) top swatch-width swatch-height (rgb 0 255 255))
    (fill-rectangle pixels width (* 5 swatch-width) top swatch-width swatch-height (rgb 255 0 255))
    (fill-rectangle pixels width (* 6 swatch-width) top swatch-width swatch-height (rgb 255 255 255))
    (fill-rectangle pixels width (* 7 swatch-width) top swatch-width swatch-height (rgb 0 0 0))))

;; Fills the whole framebuffer, one :i32 per pixel in row-major order, then
;; paints the swatches on top. This is the procedure the JVM calls once per
;; frame; it returns nothing and the caller blits the buffer afterwards.
(defproc fill-framebuffer [pixels [:i32 :*] width :i64 height :i64 phase :f64]
  (for-index y 0 height
             (for-index x 0 width
                        (buffer-set pixels (+ (* y width) x)
                                    (pixel-color (to-i32 x) (to-i32 y)
                                                 (to-i32 width) (to-i32 height) phase))))
  (draw-color-swatches pixels width height))

;;; ---------------------------------------------------------------------------
;;; Framebuffer and blitting
;;; ---------------------------------------------------------------------------

(defn pixels-to-image
  "Returns a TYPE_INT_RGB BufferedImage whose pixels are the given int array,
  so writing the array writes the image with no second copy. Values are
  0x00RRGGBB, matching (rgb red green blue) in the native code."
  [pixel-array width height]
  (let [raster (Raster/createPackedRaster
                (DataBufferInt. pixel-array (alength pixel-array))
                (int width) (int height) (int width)
                (int-array [0x00FF0000 0x0000FF00 0x000000FF])
                nil)
        color-model (DirectColorModel. 24 0x00FF0000 0x0000FF00 0x000000FF)]
    (BufferedImage. color-model raster false nil)))

(defn framebuffer
  "Allocates a width by height framebuffer of packed RGB pixels. The pixels
  live in native memory in a shared arena and the image wraps the heap int
  array they are blitted into. Close the arena with close-framebuffer when
  the window goes away."
  [width height]
  (let [arena (Arena/ofShared)
        pixel-array (int-array (* width height))]
    {:width width
     :height height
     :arena arena
     :pixels (.allocate arena (* width height 4))
     :pixel-array pixel-array
     :image (pixels-to-image pixel-array width height)}))

(defn close-framebuffer
  "Frees the native pixels of the framebuffer. The image and its array must
  not be used afterwards."
  [framebuffer]
  (.close (:arena framebuffer)))

(defn blit!
  "Copies the native framebuffer into the image with one bulk memory copy and
  returns the image. The copy is the whole blit: the image already wraps the
  destination array, so nothing else touches the pixels."
  [{:keys [pixels pixel-array image]}]
  (MemorySegment/copy pixels ValueLayout/JAVA_INT 0
                      pixel-array 0 (alength pixel-array))
  image)

(def angle-per-frame
  "Radians the sine pattern advances per rendered frame."
  0.015)

(defn frame-angle
  "The phase angle of a frame: the angle advances by angle-per-frame per
  frame and wraps once per turn, so the waves travel in one direction and
  the sine argument keeps its precision however long the window runs."
  [frame]
  (mod (* (double frame) angle-per-frame) (* 2 Math/PI)))

(defn render-frame!
  "Renders one frame into the native framebuffer and blits it into the image.
  Returns the image."
  [{:keys [pixels width height] :as framebuffer} frame]
  (fill-framebuffer pixels (long width) (long height) (frame-angle frame))
  (blit! framebuffer))

;;; ---------------------------------------------------------------------------
;;; Window
;;; ---------------------------------------------------------------------------

(defn- framebuffer-panel
  "A JPanel that paints the framebuffer image scaled up to the panel. The
  nearest-neighbour hint keeps the pixels sharp instead of smoothing them."
  [framebuffer]
  (let [image (:image framebuffer)]
    (proxy [JPanel] []
      (paintComponent [graphics]
        (proxy-super paintComponent graphics)
        (let [^Graphics2D graphics2d graphics]
          (.setRenderingHint graphics2d
                             RenderingHints/KEY_INTERPOLATION
                             RenderingHints/VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
          (.drawImage graphics2d image 0 0
                      (.getWidth this) (.getHeight this) nil))))))

(defn show
  "Opens a Swing window that shows the clodin framebuffer, scaled up so the
  pixels stay visible. A Swing timer renders a new frame at the given frames
  per second on the event dispatch thread and repaints the panel.

  Options:
    :width 320 :height 180   framebuffer size in pixels
    :fps 30                  rendered frames per second
    :scale 4                 window size as a multiple of the framebuffer
    :title \"Framebuffer\"

  Returns the JFrame. Closing the window stops the timer and frees the
  framebuffer's arena."
  [& [{:keys [width height fps scale title]
       :or {width 320 height 180 fps 30 scale 4 title "Framebuffer"}}]]
  (let [framebuffer (framebuffer width height)
        frame (atom 0)
        ;; a timer event may already be queued when the window closes, so the
        ;; callback checks this flag before it touches the freed pixels
        closed (atom false)
        panel (framebuffer-panel framebuffer)
        window (doto (JFrame. title)
                 (.setDefaultCloseOperation JFrame/DISPOSE_ON_CLOSE)
                 (.setContentPane panel))
        timer (Timer. (int (Math/round (/ 1000.0 fps)))
                      (proxy [ActionListener] []
                        (actionPerformed [_]
                          (when-not @closed
                            (render-frame! framebuffer (swap! frame inc))
                            (.repaint panel)))))]
    (render-frame! framebuffer 0)
    (doto panel
      (.setPreferredSize (Dimension. (* width scale) (* height scale))))
    (.addWindowListener window
                        (proxy [WindowAdapter] []
                          (windowClosing [_]
                            (reset! closed true)
                            (.stop timer)
                            (close-framebuffer framebuffer))))
    (.start timer)
    (.pack window)
    (.setLocationRelativeTo window nil)
    (.setVisible window true)
    window))

(defn -main
  [& _]
  (SwingUtilities/invokeLater #(show)))

;;; ---------------------------------------------------------------------------
;;; Tests
;;; ---------------------------------------------------------------------------

(deftest test-rgb
  (is (= 0x00FF0000 (rgb 255 0 0)))
  (is (= 0x0000FF00 (rgb 0 255 0)))
  (is (= 0x000000FF (rgb 0 0 255)))
  (is (= 0x00FFFFFF (rgb 255 255 255)))
  (is (= 0 (rgb 0 0 0))))

(deftest test-sine-channel
  (testing "the wave is centred on 128 and spans 1..255"
    (is (= 128 (sine-channel 0.0 0.0)))
    (is (= 255 (sine-channel 0.0 (/ Math/PI 2))))
    (is (= 1 (sine-channel 0.0 (- (/ Math/PI 2))))))
  (testing "a phase shift is the same as an angle shift"
    (is (= (sine-channel 0.0 (/ Math/PI 2))
           (sine-channel (/ Math/PI 2) 0.0)))))

(deftest test-pixel-color
  (testing "every channel of a pixel is in range"
    (let [color (pixel-color 3 7 64 32 0.0)
          red (quot color 65536)
          green (quot (rem color 65536) 256)
          blue (rem color 256)]
      (is (<= 1 red 255))
      (is (<= 1 green 255))
      (is (<= 1 blue 255))))
  (testing "the waves vary across the framebuffer"
    (is (not= (pixel-color 0 0 64 32 0.0) (pixel-color 1 0 64 32 0.0)))
    (is (not= (pixel-color 0 0 64 32 0.0) (pixel-color 0 1 64 32 0.0))))
  (testing "the phase animates the pixel"
    (is (not= (pixel-color 3 7 64 32 0.0) (pixel-color 3 7 64 32 1.0)))))

(deftest test-fill-framebuffer-swatches
  (testing "the bottom row holds the eight packed RGB values"
    (let [{:keys [pixels] :as framebuffer} (framebuffer 8 8)]
      (try
        (fill-framebuffer pixels 8 8 0.0)
        (is (= [0x00FF0000 0x0000FF00 0x000000FF 0x00FFFF00
                0x0000FFFF 0x00FF00FF 0x00FFFFFF 0x00000000]
               (mapv (fn [column]
                       (.getAtIndex pixels ValueLayout/JAVA_INT
                                    (+ (* 7 8) column)))
                     (range 8))))
        (finally
          (close-framebuffer framebuffer))))))

(deftest test-fill-framebuffer-pixels
  (testing "every pixel is a packed RGB value with no alpha bits"
    (let [{:keys [pixels] :as framebuffer} (framebuffer 16 16)]
      (try
        (fill-framebuffer pixels 16 16 0.5)
        (is (every? (fn [pixel-index]
                      (let [pixel (.getAtIndex pixels ValueLayout/JAVA_INT pixel-index)]
                        (and (<= 0 pixel) (<= pixel 0x00FFFFFF))))
                    (range (* 16 16))))
        (finally
          (close-framebuffer framebuffer))))))

(deftest test-blit
  (testing "blit! copies the native pixels into the image"
    (let [{:keys [pixels] :as framebuffer} (framebuffer 2 1)]
      (try
        (.setAtIndex pixels ValueLayout/JAVA_INT 0 (int 0x00FF0000))
        (.setAtIndex pixels ValueLayout/JAVA_INT 1 (int 0x000000FF))
        (let [image (blit! framebuffer)]
          (is (= BufferedImage/TYPE_INT_RGB (.getType image)))
          ;; getRGB always adds an opaque alpha, so mask it off
          (is (= 0x00FF0000 (bit-and 0xFFFFFF (.getRGB image 0 0))))
          (is (= 0x000000FF (bit-and 0xFFFFFF (.getRGB image 1 0)))))
        (finally
          (close-framebuffer framebuffer))))))

(deftest test-frame-angle
  (is (= 0.0 (frame-angle 0)))
  (is (= angle-per-frame (frame-angle 1)))
  (is (< (frame-angle 0) (frame-angle 1) (frame-angle 2)))
  (is (< (frame-angle 1000) (* 2 Math/PI))))

;;; Render one frame and check that the blit reached the image, so the whole
;;; path native pixels -> int array -> image is covered without a window.
(deftest test-render-frame
  (let [{:keys [image] :as framebuffer} (framebuffer 8 8)]
    (try
      (is (identical? image (render-frame! framebuffer 0)))
      (is (= 0x00FF0000 (bit-and 0xFFFFFF (.getRGB image 0 7))))
      (finally
        (close-framebuffer framebuffer)))))

(comment
  (show {:fps 60})
  (render-frame! (framebuffer 64 36) 128)
  )

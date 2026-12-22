(ns org.clojuriststogether.app.zip)

(def ^:private crc-table
  (let [table (js/Uint32Array. 256)]
    (dotimes [n 256]
      (aset table n (loop [c n k 0]
                      (if (= k 8)
                        c
                        (recur (if (odd? c)
                                 (bit-xor 0xEDB88320 (unsigned-bit-shift-right c 1))
                                 (unsigned-bit-shift-right c 1))
                               (inc k))))))
    table))

(defn crc32 [^js bytes]
  (loop [i 0 c 0xFFFFFFFF]
    (if (< i (.-length bytes))
      (recur (inc i) (bit-xor (aget crc-table (bit-and (bit-xor c (aget bytes i)) 0xFF))
                              (unsigned-bit-shift-right c 8)))
      (unsigned-bit-shift-right (bit-xor c 0xFFFFFFFF) 0))))

(def ^:private encoder (js/TextEncoder.))

(def ^:private dos-date (bit-or (bit-shift-left 0 9) (bit-shift-left 1 5) 1))

(defn- header [signature name data crc offset]
  (let [central? (some? offset)
        size (+ (if central? 46 30) (.-length name))
        buffer (js/Uint8Array. size)
        view (js/DataView. (.-buffer buffer))
        fields (concat [[:u32 signature]]
                       (when central? [[:u16 20]])
                       [[:u16 20] [:u16 0x0800] [:u16 0] [:u16 0] [:u16 dos-date]
                        [:u32 crc] [:u32 (.-length data)] [:u32 (.-length data)]
                        [:u16 (.-length name)] [:u16 0]]
                       (when central? [[:u16 0] [:u16 0] [:u16 0] [:u32 0] [:u32 offset]]))]
    (reduce (fn [position [kind value]]
              (case kind
                :u16 (do (.setUint16 view position value true) (+ position 2))
                :u32 (do (.setUint32 view position value true) (+ position 4))))
            0 fields)
    (.set buffer name (- size (.-length name)))
    buffer))

(defn- concat-bytes [parts]
  (let [out (js/Uint8Array. (reduce + (map #(.-length ^js %) parts)))]
    (reduce (fn [position ^js part] (.set out part position) (+ position (.-length part))) 0 parts)
    out))

(defn zip [entries]
  (let [files (loop [entries entries offset 0 files []]
                (if-let [[[name data] & more] (seq entries)]
                  (let [name (.encode encoder name)
                        crc (crc32 data)
                        local (header 0x04034b50 name data crc nil)]
                    (recur more (+ offset (.-length local) (.-length data))
                           (conj files {:name name :data data :crc crc :offset offset :local local})))
                  files))
        body (mapcat (juxt :local :data) files)
        body-size (reduce + (map #(.-length ^js %) body))
        central (map #(header 0x02014b50 (:name %) (:data %) (:crc %) (:offset %)) files)
        central-size (reduce + (map #(.-length ^js %) central))
        end (js/Uint8Array. 22)
        view (js/DataView. (.-buffer end))]
    (.setUint32 view 0 0x06054b50 true)
    (.setUint16 view 8 (count files) true)
    (.setUint16 view 10 (count files) true)
    (.setUint32 view 12 central-size true)
    (.setUint32 view 16 body-size true)
    (concat-bytes (concat body central [end]))))

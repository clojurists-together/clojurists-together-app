(ns org.clojuriststogether.app.cashflow-xlsx
  (:require [clojure.string :as str]
            [org.clojuriststogether.app.cashflow :as cf]
            [org.clojuriststogether.app.zip :as zip]))

(defn- column-name [index]
  (loop [n (inc index) name ""]
    (if (pos? n)
      (recur (quot (dec n) 26) (str (char (+ 65 (mod (dec n) 26))) name))
      name)))

(defn- raw-forecast-rows [{:keys [months rows] :as forecast}]
  (into [(into ["Member" "Currency"] (map #(str % " " (cf/month-kind forecast %)) months))]
        (mapcat
         (fn [[currency members]]
           (let [developers (filter #(= "developer" (:type %)) members)
                 companies (filter #(= "company" (:type %)) members)
                 other (filter #(= "other" (:type %)) members)]
             (concat [(into ["Baseline net receipts" (str/upper-case currency)]
                            (map #(cf/major currency %) (cf/total members :baseline (count months))))]
                     [(into ["Scenario net receipts" (str/upper-case currency)]
                            (map #(cf/major currency %) (cf/total members :values (count months))))]
                     [(with-meta (into ["Developer members" (str/upper-case currency)]
                                       (map #(cf/major currency %) (cf/total developers :values (count months)))) {:detail true})]
                     (for [member companies]
                       (with-meta (into [(str (:name member) (when-let [state (:subscription-state member)] (str " — " state))) (str/upper-case currency)]
                                        (map #(cf/major currency %) (:values member))) {:detail true}))
                     (when (seq other)
                       [(with-meta (into ["Other subscription receipts" (str/upper-case currency)]
                                         (map #(cf/major currency %) (cf/total other :values (count months)))) {:detail true})]))))
         (sort-by key (group-by :currency rows)))))

(defn- forecast-rows [forecast]
  (let [rows (raw-forecast-rows forecast)]
    (vec
     (map-indexed
      (fn [i row]
        (if (= "Scenario net receipts" (first row))
          (let [details (take-while #(-> % meta :detail) (drop (inc i) rows))
                n (count details)]
            (mapv (fn [c value]
                    (if (and (>= c 2) (number? value))
                      {:formula (str "SUM(" (column-name c) (+ i 2) ":" (column-name c) (+ i 1 n) ")")
                       :value (reduce + (filter number? (map #(nth % c nil) details)))}
                      value)) (range) row))
          row)) rows))))

(defn- number-value [x] (if (number? x) x (js/parseFloat (cf/decimal x))))

(defn- assumption-rows [forecast generated-at]
  (concat [["Assumptions" "Value"] ["Generated at (UTC)" (cf/instant-str generated-at)]
           ["Source" "Stripe subscriptions and member database"]
           ["Estimated fee method" cf/fee-method]
           ["Fallback fee (%)" (number-value (get-in forecast [:options :fee-percent] 0))]
           ["Fallback fixed fee per payment (each currency)" (number-value (get-in forecast [:options :fee-fixed] 0))]
           ["Timing" cf/timing]
           ["Forecast basis" cf/assumptions]
           ["Cancellation scenarios" "No receipts from the selected month onwards; no Stripe changes."]]
          (for [r (:rows forecast) :when (:cancel-month r)]
            [(str (:name r) " (member " (:id r) ")") (str (:cancel-month r))])
          (for [r (:rows forecast)
                :let [samples (get-in forecast [:options :fee-models
                                                [(:customer r) (:currency r)]])]
                :when (:customer r)]
            [(str (:name r) " fee history (" (str/upper-case (:currency r)) ")")
             (if (seq samples)
               (str (count samples) " payments; gross " (cf/major-str (:currency r) (reduce + (map :gross samples)))
                    "; fees " (cf/major-str (:currency r) (reduce + (map :fee samples)))) "Fallback fees")])
          (map (fn [{:keys [name url monthly billing reason]}]
                 [name (str reason "; "
                            (if monthly
                              (str (str/upper-case (:currency monthly)) " "
                                   (cf/format-monthly (:currency monthly) (:amount monthly) false) "/month before fees")
                              "Monthly amount unavailable")
                            "; " (:amount-label billing) ": "
                            (if (some? (:amount billing))
                              (str (str/upper-case (:currency billing)) " " (cf/major-str (:currency billing) (:amount billing))) "Unavailable")
                            "; " (:due-label billing) ": " (or (:due billing) (:due-note billing) "No due date set")
                            (when (:invoice-date billing) (str "; Invoice issued " (:invoice-date billing)))
                            (when (:next-attempt billing) (str "; Next payment attempt " (:next-attempt billing)))
                            "; " url)]) (:warnings forecast))))

(defn- xml-text [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace #"[\x00-\x08\x0B\x0C\x0E-\x1F￾￿]"
                   #(str "_x" (.padStart (.toString (.charCodeAt % 0) 16) 4 "0") "_"))))

(def ^:private number-style 1)
(def ^:private text-style 2)

(defn- cell [row column value]
  (let [ref (str (column-name column) (inc row))]
    (cond
      (map? value)
      (str "<c r=\"" ref "\" s=\"" number-style "\"><f>" (xml-text (:formula value)) "</f><v>" (:value value) "</v></c>")

      (number? value)
      (str "<c r=\"" ref "\" s=\"" number-style "\"><v>" value "</v></c>")

      :else
      (str "<c r=\"" ref "\" s=\"" text-style "\" t=\"inlineStr\"><is><t xml:space=\"preserve\">" (xml-text value) "</t></is></c>"))))

(def ^:private xml-header "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")

(def ^:private main-ns "http://schemas.openxmlformats.org/spreadsheetml/2006/main")

(defn- sheet [rows widths row-height]
  (let [grouped? (some #(:detail (meta %)) rows)]
    (str xml-header
         "<worksheet xmlns=\"" main-ns "\">"
         "<sheetPr><outlinePr summaryBelow=\"0\"/></sheetPr>"
         "<sheetViews><sheetView workbookViewId=\"0\">"
         "<pane xSplit=\"2\" ySplit=\"1\" topLeftCell=\"C2\" activePane=\"bottomRight\" state=\"frozen\"/>"
         "<selection pane=\"bottomRight\"/></sheetView></sheetViews>"
         "<sheetFormatPr defaultRowHeight=\"15\"" (when grouped? " outlineLevelRow=\"1\"") "/>"
         "<cols>"
         (apply str (map-indexed (fn [i width] (str "<col min=\"" (inc i) "\" max=\"" (inc i) "\" width=\"" width "\" customWidth=\"1\"/>")) widths))
         "</cols><sheetData>"
         (apply str (map-indexed (fn [i values]
                                   (str "<row r=\"" (inc i) "\" ht=\"" row-height "\" customHeight=\"1\""
                                        (when (:detail (meta values)) " outlineLevel=\"1\"") ">"
                                        (apply str (map-indexed #(cell i %1 %2) values))
                                        "</row>"))
                                 rows))
         "</sheetData></worksheet>")))

(def ^:private sheet-names ["Cashflow" "Assumptions"])

(def ^:private content-types
  (str xml-header
       "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
       "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
       "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
       "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
       "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
       (apply str (for [i (range 1 (inc (count sheet-names)))]
                    (str "<Override PartName=\"/xl/worksheets/sheet" i ".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")))
       "</Types>"))

(def ^:private relationship-ns "http://schemas.openxmlformats.org/package/2006/relationships")

(def ^:private office-ns "http://schemas.openxmlformats.org/officeDocument/2006/relationships")

(def ^:private root-rels
  (str xml-header
       "<Relationships xmlns=\"" relationship-ns "\">"
       "<Relationship Id=\"rId1\" Type=\"" office-ns "/officeDocument\" Target=\"xl/workbook.xml\"/>"
       "</Relationships>"))

(def ^:private workbook-rels
  (str xml-header
       "<Relationships xmlns=\"" relationship-ns "\">"
       (apply str (for [i (range 1 (inc (count sheet-names)))]
                    (str "<Relationship Id=\"rId" i "\" Type=\"" office-ns "/worksheet\" Target=\"worksheets/sheet" i ".xml\"/>")))
       "<Relationship Id=\"rId" (inc (count sheet-names)) "\" Type=\"" office-ns "/styles\" Target=\"styles.xml\"/>"
       "</Relationships>"))

(def ^:private workbook-xml
  (str xml-header
       "<workbook xmlns=\"" main-ns "\" xmlns:r=\"" office-ns "\">"
       "<sheets>"
       (apply str (map-indexed (fn [i name] (str "<sheet name=\"" name "\" sheetId=\"" (inc i) "\" r:id=\"rId" (inc i) "\"/>")) sheet-names))
       "</sheets><calcPr calcId=\"191029\" fullCalcOnLoad=\"1\"/></workbook>"))

(def ^:private styles
  (str xml-header
       "<styleSheet xmlns=\"" main-ns "\">"
       "<fonts count=\"1\"><font><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font></fonts>"
       "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill></fills>"
       "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>"
       "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
       "<cellXfs count=\"3\">"
       "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
       "<xf numFmtId=\"4\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>"
       "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyAlignment=\"1\"><alignment vertical=\"center\" wrapText=\"1\"/></xf>"
       "</cellXfs>"
       "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
       "</styleSheet>"))

(def ^:private encoder (js/TextEncoder.))

(defn workbook [forecast generated-at]
  (zip/zip
   (for [[name text] [["[Content_Types].xml" content-types]
                      ["_rels/.rels" root-rels]
                      ["xl/workbook.xml" workbook-xml]
                      ["xl/_rels/workbook.xml.rels" workbook-rels]
                      ["xl/styles.xml" styles]
                      ["xl/worksheets/sheet1.xml" (sheet (forecast-rows forecast)
                                                         (cons 38 (repeat (inc (count (:months forecast))) 16)) 32)]
                      ["xl/worksheets/sheet2.xml" (sheet (assumption-rows forecast generated-at) [42 110] 75)]]]
     [name (.encode encoder text)])))

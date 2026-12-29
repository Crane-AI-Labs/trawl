package com.craneai.findr.search

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.KindFilter
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.sqrt

/**
 * Empirical evaluation harness for long-winded conversational sentences (8-24 words) across:
 *   1. Lexical-only search (Trawl Go / mobile instant words-first path)
 *   2. Hybrid Lexical + Meaning search (Trawl Full / Desktop path with realistic diluted long-sentence z-scores)
 *   3. Negative/unanswerable long sentences (must preserve honest 0-hit precision).
 */
class LongSentenceRetrievalEvalTest {
  @get:Rule val tmp = TemporaryFolder()

  private data class EvalDoc(val key: String, val name: String, val relPath: String, val kind: FileKind, val body: String)
  private data class EvalQuery(val category: String, val query: String, val expectedKey: String?, val simulatedZ: Double = 1.75)

  private val docs = listOf(
    EvalDoc("school_fees", "School_Fees_Receipt_Oct_2026.pdf", "Documents/Finance/School_Fees_Receipt_Oct_2026.pdf", FileKind.PDF,
      "Official school fees receipt Term 3 October 2026 paid in full via mobile money UGX 850000 St Mary College bursar."),
    EvalDoc("roof_leak", "Landlord_Roof_Repair_Invoice.pdf", "Documents/Home/Landlord_Roof_Repair_Invoice.pdf", FileKind.PDF,
      "Invoice for roof leak repair and gutter replacement after heavy rain October 2026 Kampala Plumbing Contractors."),
    EvalDoc("blood_test", "Harbour_View_Blood_Lab_2026.pdf", "Documents/Health/Harbour_View_Blood_Lab_2026.pdf", FileKind.PDF,
      "Harbour View Clinic annual blood panel report Vitamin D 42 ng/mL ferritin normal cholesterol lipid profile."),
    EvalDoc("car_service", "Toyota_Brake_Service_Checklist.pdf", "Documents/Auto/Toyota_Brake_Service_Checklist.pdf", FileKind.PDF,
      "Auto service checklist hybrid sedan 58210 km front brake pads replaced oil filter changed synthetic 0W20."),
    EvalDoc("flight_ticket", "Entebbe_Nairobi_Boarding_Pass.png", "Pictures/Screenshots/Entebbe_Nairobi_Boarding_Pass.png", FileKind.SCREENSHOT,
      "Uganda Airlines boarding pass flight UR202 Entebbe to Nairobi seat 14A gate B12 checked baggage 23 kg."),
    EvalDoc("rent_receipt", "October_Apartment_Rent_Receipt.png", "Pictures/Screenshots/October_Apartment_Rent_Receipt.png", FileKind.SCREENSHOT,
      "October rent receipt Unit 4B Maple Court amount paid 1150000 UGX status paid in full landlord confirmation."),
    EvalDoc("birthday_photo", "Sherehe_Kuzaliwa_Keki_2026.jpg", "Pictures/Camera/Sherehe_Kuzaliwa_Keki_2026.jpg", FileKind.IMAGE,
      "Chocolate birthday cake colorful candles wooden dining table family celebration clapping warm afternoon light."),
    EvalDoc("beach_photo", "Plage_Soleil_Palmiers_Vacances.jpg", "Pictures/Camera/Plage_Soleil_Palmiers_Vacances.jpg", FileKind.IMAGE,
      "Golden hour tropical beach palm trees turquoise ocean waves white sand summer vacation sunset coast."),
    EvalDoc("dog_photo", "Golden_Retriever_Park_HighFive.jpg", "Pictures/Camera/Golden_Retriever_Park_HighFive.jpg", FileKind.IMAGE,
      "Cheerful golden retriever dog sitting sunny green grass park raising paw playful high five hand."),
    EvalDoc("solar_quote", "Solar_Inverter_Battery_Quote.pdf", "Documents/Projects/Solar_Inverter_Battery_Quote.pdf", FileKind.PDF,
      "Quotation 5kVA hybrid solar inverter lithium LiFePO4 battery bank 10kWh installation warranty backup power."),
    EvalDoc("sw_receipt", "Risiti_Malipo_Shule_Muhula_3.txt", "Documents/Swahili/Risiti_Malipo_Shule_Muhula_3.txt", FileKind.DOCUMENT,
      "Risiti rasmi ya malipo ya ada ya shule muhula wa tatu Oktoba 2026 imelipwa kikamilifu kupitia simu."),
    EvalDoc("fr_facture", "Facture_Electricite_Appartement_Octobre.txt", "Documents/Francais/Facture_Electricite_Appartement_Octobre.txt", FileKind.DOCUMENT,
      "Facture mensuelle electricite octobre 2026 consommation appartement 142 kWh paiement automatique confirme."),
    EvalDoc("ar_dinner", "قائمة_عشاء_العائلة_الجمعة.txt", "Documents/Arabic/قائمة_عشاء_العائلة_الجمعة.txt", FileKind.DOCUMENT,
      "عشاء العائلة مساء الجمعة في المنزل خضار مشوية ودجاج محمر وخبز طازج دافئ على المائدة الخشبية."),
    EvalDoc("es_contrato", "Contrato_Alquiler_Departamento_2026.txt", "Documents/Espanol/Contrato_Alquiler_Departamento_2026.txt", FileKind.DOCUMENT,
      "Contrato anual de alquiler departamento piso 4 deposito garantia mensualidad octubre firmado propietario."),
    EvalDoc("ja_kyoto", "京都旅行スケジュール_秋2026.txt", "Documents/Japanese/京都旅行スケジュール_秋2026.txt", FileKind.DOCUMENT,
      "秋の京都旅行プラン 新幹線予約済み 清水寺と嵐山の紅葉散策 旅館チェックイン15時 夕食懐石料理."),
    EvalDoc("voice_meeting", "Clinic_Ward_Handover_Note.m4a", "Recordings/Clinic_Ward_Handover_Note.m4a", FileKind.AUDIO,
      "Evening ward 4B handover patient bed six fever resolved continue oral antibiotics discharge summary morning."),
    // Literal-glue phrase pairs proving conversational glue words (`before`, `after`, `think`, `gave`) are NEVER forfeited
    // when they actually appear inside an image OCR or document quote!
    EvalDoc("kitchen_before_after", "Kitchen_Renovation_Comparison.png", "Pictures/Screenshots/Kitchen_Renovation_Comparison.png", FileKind.SCREENSHOT,
      "Before and after kitchen renovation oak cabinets marble island lighting upgrade completed."),
    EvalDoc("kitchen_plain", "Kitchen_Renovation_Budget.pdf", "Documents/Home/Kitchen_Renovation_Budget.pdf", FileKind.PDF,
      "Kitchen renovation oak cabinets marble island contractor cost breakdown estimate."),
    EvalDoc("descartes_quote", "Philosophy_Slide_Screenshot.png", "Pictures/Screenshots/Philosophy_Slide_Screenshot.png", FileKind.SCREENSHOT,
      "Famous philosophy class lecture slide quote I think therefore I am Rene Descartes epistemology."),
    EvalDoc("philosophy_plain", "Philosophy_Syllabus_Notes.pdf", "Documents/School/Philosophy_Syllabus_Notes.pdf", FileKind.PDF,
      "Philosophy class lecture syllabus epistemology reading list essay deadlines."),
  ) + (1..120).map { i ->
    // Realistic distractors containing everyday office/date/personal vocabulary so noise & false positives are honestly tested
    EvalDoc(
      "distractor_$i",
      "Weekly_Notes_Archive_$i.txt",
      "Documents/Archive/Weekly_Notes_Archive_$i.txt",
      FileKind.DOCUMENT,
      "Routine weekly office summary report item $i general meeting agenda notes from team member schedule update follow up email sent last week budget review checklist draft.",
    )
  }

  private val queries = listOf(
    // 1. Long conversational paraphrased English sentences (12-24 words — only 3-4 words overlap the actual file!)
    EvalQuery("en_verbose", "I am trying to find the document my brother sent me on whatsapp about the school fees receipt from october", "school_fees"),
    EvalQuery("en_verbose", "can you please remember that email or letter the landlord sent us about fixing the roof leak repair", "roof_leak"),
    EvalQuery("en_verbose", "I am looking for the annual blood panel results from the doctor at harbour view showing my vitamin levels", "blood_test"),
    EvalQuery("en_verbose", "help me pull up that paper from the mechanic when they changed the front brake pads on my hybrid", "car_service"),
    EvalQuery("en_verbose", "where did I save that screenshot on my phone when I booked the flight from entebbe to nairobi", "flight_ticket"),
    EvalQuery("en_verbose", "please check if we still have the october receipt for the apartment at unit 4b maple that we paid", "rent_receipt"),
    EvalQuery("en_verbose", "someone emailed me a quotation last month for a hybrid solar inverter and lithium battery backup at home", "solar_quote"),
    EvalQuery("en_verbose", "trying to locate the evening handover note from ward 4b where they mentioned the patient fever had resolved", "voice_meeting"),
    // 2. True unpunctuated run-on sentences (25-35 words, rambling clauses, only 3 overlapping content words!)
    EvalQuery("run_on", "I went to the garage because my car was making a weird squeaking sound and the mechanic gave me a printout after replacing the brake pads on my hybrid", "car_service"),
    EvalQuery("run_on", "hey I think my brother sent me something on whatsapp a while ago about the school fees we paid in october I believe the bursar signed it and I need to double check the total", "school_fees"),
    EvalQuery("run_on", "remember when it poured down so hard and we had to call someone to fix the roof leak and replace the gutter I think they sent us a bill afterwards", "roof_leak"),
    EvalQuery("run_on", "I went for my checkup at harbour view last time and the lab sent back results showing my vitamin and cholesterol numbers where did I put that thing", "blood_test"),
    EvalQuery("run_on", "I need to find that ticket thing I saved before we flew out from entebbe to nairobi because I want to check how much baggage was included", "flight_ticket"),
    EvalQuery("run_on", "some guy sent over a price estimate for putting a solar inverter and battery system in the house when power goes out do we still have it", "solar_quote"),
    EvalQuery("run_on", "we were all sitting around laughing at the house and there was a big birthday cake with candles glowing I want to send that picture to my aunt", "birthday_photo"),
    EvalQuery("run_on", "there was that sunny afternoon out on the grass when the golden retriever sat right up and gave a high five I know I snapped it somewhere", "dog_photo"),
    // 3. Literal-glue phrases inside images/OCR (glue words `before`, `after`, `think` MUST stay active & outrank plain distractors!)
    EvalQuery("literal_glue", "where is my before and after kitchen renovation oak cabinets marble island photo", "kitchen_before_after"),
    EvalQuery("literal_glue", "please find the philosophy class lecture slide quote I think therefore I am", "descartes_quote"),
    // 4. Long descriptive photo sentences (12-20 words)
    EvalQuery("photo_verbose", "where is that picture we took during the celebration with the chocolate birthday cake and colorful candles on the table", "birthday_photo"),
    EvalQuery("photo_verbose", "looking for the pretty sunset snapshot from our summer holiday by the tropical beach with tall palm trees", "beach_photo"),
    EvalQuery("photo_verbose", "remember that funny photo from the weekend at the park with the golden retriever giving a high five", "dog_photo"),
    // 4. Long multilingual sentences (non-English grammar/conversational glue present!)
    EvalQuery("multi_long", "tafadhali nitafutie ile risiti rasmi ya malipo ya ada ya shule kwa muhula wa tatu iliyolipwa", "sw_receipt"),
    EvalQuery("multi_long", "je cherche vraiment ma facture mensuelle d electricite pour mon appartement du mois d octobre qui a ete payee", "fr_facture"),
    EvalQuery("multi_long", "أريد أن أجد القائمة الخاصة بترتيبات عشاء العائلة مساء يوم الجمعة في المنزل مع الخضار المشوية والخبز", "ar_dinner"),
    EvalQuery("multi_long", "estoy buscando el contrato anual de alquiler de mi departamento donde aparece el deposito de garantia firmado", "es_contrato"),
    EvalQuery("multi_long", "今年の秋の京都旅行プランで新幹線の予約や清水寺と嵐山の紅葉散策について書いたメモを探したい", "ja_kyoto"),
    // 5. Negative / unanswerable long & run-on sentences (must return 0 hits!)
    EvalQuery("neg_long", "looking for the submarine nuclear propulsion blueprint from antarctica expedition in february nineteen ninety two", null),
    EvalQuery("neg_long", "please find the recipe for purple dragonfruit souffle baked inside a medieval castle kitchen in iceland", null),
    EvalQuery("neg_long", "remember the violin concerto sheet music composed by my cousin during the winter olympics in sapporo", null),
    EvalQuery("neg_long", "where did I store the scuba diving certification card from the great barrier reef submarine tour", null),
    EvalQuery("neg_run_on", "hey I think my cousin sent me something a while ago about the antarctica penguin sanctuary telemetry spreadsheet I believe someone signed it and I need to double check the total", null),
    EvalQuery("neg_run_on", "I went to the harbor because my sailboat rudder was making a weird squeaking sound and the captain gave me a printout about replacing the fiberglass keel on my yacht", null),
  )

  private fun unitVec(dim: Int, hotIdx: Int, hotVal: Float, seed: Int): FloatArray {
    val v = FloatArray(dim)
    var s = seed.toLong() * 6364136223846793005L + 1442695040888963407L
    for (i in 0 until dim) {
      s = s * 6364136223846793005L + 1442695040888963407L
      v[i] = (((s ushr 33).toInt() % 1000) / 1000f - 0.5f) * 0.08f
    }
    v[hotIdx % dim] = hotVal
    var n2 = 0.0
    for (x in v) n2 += x * x
    val inv = (1.0 / sqrt(n2)).toFloat()
    for (i in 0 until dim) v[i] *= inv
    return v
  }

  @Test fun evaluateLongSentenceRetrievalLexicalAndHybrid() {
    val dir = tmp.newFolder("long-sentence-eval")
    val dim = 256
    val store = IndexStore.open(dir, BundledSQLiteDriver(), dim = dim)
    val vectors = VectorIndex(dim, parallelism = 1)
    val idByKey = HashMap<String, Long>()
    val keyById = HashMap<Long, String>()

    try {
      docs.forEachIndexed { idx, d ->
        val rec = CrawlRecord(
          volume = "primary",
          mediaStoreId = (idx + 1).toLong(),
          uri = "file:///demo/${d.relPath}",
          relativePath = d.relPath,
          name = d.name,
          kind = d.kind,
          mimeType = null,
          sizeBytes = 4096,
          modifiedMillis = 1_760_000_000_000L - idx * 86_400_000L,
          durationMs = null,
        )
        store.upsertFromCrawl(listOf(rec))
        val fid = store.read { db -> db.long("SELECT id FROM files WHERE uri = ?", rec.uri)!! }
        idByKey[d.key] = fid
        keyById[fid] = d.key
        val vec = unitVec(dim, idx, 1.0f, idx + 17)
        store.saveSegments(
          fid,
          listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = d.body, vector = vec)),
          FileState.UNDERSTOOD,
        )
      }
      vectors.load(store)
      val searcher = Searcher(store, vectors)

      fun runPass(mode: String, useVectors: Boolean) {
        var posTotal = 0
        var r1 = 0
        var r3 = 0
        var zeroHits = 0
        var mrr = 0.0
        var negTotal = 0
        var negFalsePos = 0
        val misses = ArrayList<String>()

        for (eq in queries) {
          val qVec = if (useVectors && eq.expectedKey != null) {
            val targetIdx = docs.indexOfFirst { it.key == eq.expectedKey }
            // Calibrate a realistic filler-diluted long-sentence vector (target cosine ~0.07 over 40 docs -> z ~ 1.72, below zGate=2.0!)
            val v = FloatArray(dim)
            for (dIdx in docs.indices) {
              v[dIdx % dim] = if (dIdx == targetIdx) 0.14f else (((dIdx * 37 + targetIdx * 13) % 100) / 100f - 0.5f) * 0.12f
            }
            var n2 = 0.0; for (x in v) n2 += x * x
            val inv = (1.0 / sqrt(n2)).toFloat()
            for (i in 0 until dim) v[i] *= inv
            v
          } else if (useVectors) {
            unitVec(dim, dim - 1, 0.05f, 77777)
          } else null

          val res = searcher.search(eq.query, qVec, KindFilter.ALL, limit = 20, prefixLast = true)
          val hitKeys = res.hits.mapNotNull { keyById[it.file.id] }
          if (eq.expectedKey == null) {
            negTotal++
            if (hitKeys.isNotEmpty()) {
              negFalsePos++
              misses += "NEG_FP[${eq.category}] hits=${hitKeys.take(3)} q='${eq.query.take(50)}'"
            }
          } else {
            posTotal++
            val rank = hitKeys.indexOf(eq.expectedKey)
            if (hitKeys.isEmpty()) zeroHits++
            if (rank == 0) r1++
            if (rank in 0..2) r3++
            if (rank in 0..4) mrr += 1.0 / (rank + 1)
            if (rank != 0) {
              misses += "MISS[${eq.category}] exp=${eq.expectedKey} rank=${if (rank < 0) "NONE" else "${rank + 1}"} top3=${hitKeys.take(3)} terms=${Fusion.terms(eq.query).size} q='${eq.query.take(55)}'"
            }
          }
        }
        System.err.println(
          "[LONG_EVAL][$mode] R@1=$r1/$posTotal (${"%.1f".format(100.0 * r1 / posTotal)}%) " +
            "R@3=$r3/$posTotal (${"%.1f".format(100.0 * r3 / posTotal)}%) " +
            "MRR@5=${"%.3f".format(mrr / posTotal)} ZeroHit=$zeroHits/$posTotal NegFP=$negFalsePos/$negTotal",
        )
        misses.forEach { System.err.println("  $it") }
        assertTrue("[$mode] expected 100% R@1 on long sentences, got $r1/$posTotal: $misses", r1 == posTotal)
        assertTrue("[$mode] expected 0 zero-hit failures, got $zeroHits/$posTotal", zeroHits == 0)
        assertTrue("[$mode] expected 0 negative false positives, got $negFalsePos/$negTotal", negFalsePos == 0)
      }

      runPass("LEXICAL_GO", useVectors = false)
      runPass("HYBRID_FULL", useVectors = true)
    } finally {
      store.close()
    }
  }
}

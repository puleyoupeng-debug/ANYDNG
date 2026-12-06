package com.anycam.mobile.color

/**
 * FotuFilm v3's complete 44-stock catalog. Each entry renders through a 33³ LUT
 * evaluated by the upstream spectral exposure/developer/print model, not a
 * hand-tuned channel-curve approximation. Grain follows the stock's calibrated
 * relative strength; the existing mobile grain kernel supplies the texture.
 */
object FilmLooks {
    private fun stock(
        id: String,
        label: String,
        group: String,
        grain: Float,
    ) = LookPreset(
        id = "film_$id",
        name = label,
        category = "FotuFilm",
        description = "$group · 光谱显影",
        filmId = id,
        grain = grain,
    )

    val ALL: List<LookPreset> = listOf(
        stock("portra400", "Portra 400", "彩色负片 · 柯达", 0.090f),
        stock("ektar100", "Ektar 100", "彩色负片 · 柯达", 0.060f),
        stock("gold200", "Gold 200", "彩色负片 · 柯达", 0.105f),
        stock("ultramax400", "UltraMax 400", "彩色负片 · 柯达", 0.110f),
        stock("kodacolor100", "Kodacolor 100", "彩色负片 · 柯达", 0.100f),
        stock("pro400h", "PRO 400H", "彩色负片 · 富士", 0.040f),
        stock("pro160ns", "PRO 160NS", "彩色负片 · 富士", 0.030f),
        stock("superia200", "Superia 200", "彩色负片 · 富士", 0.040f),
        stock("superia400", "Superia X-TRA 400", "彩色负片 · 富士", 0.040f),
        stock("c200", "C200", "彩色负片 · 富士", 0.040f),
        stock("reala100", "Reala 100", "彩色负片 · 富士", 0.040f),
        stock("reala500d", "Reala 500D", "彩色负片 · 富士", 0.040f),
        stock("verita200d", "VERITA 200D", "彩色负片 · 富士", 0.067f),
        stock("lomocolor100", "Color Negative 100", "彩色负片 · 其他", 0.065f),
        stock("phoenix200", "Harman Phoenix 200", "彩色负片 · 其他", 0.180f),
        stock("cinestill400d", "CineStill 400D", "彩色负片 · 其他", 0.075f),
        stock("cinestill800t", "CineStill 800T", "彩色负片 · 其他", 0.071f),
        stock("vision500t", "Vision3 500T", "电影卷", 0.071f),
        stock("vision250d", "Vision3 250D", "电影卷", 0.063f),
        stock("eterna500", "Eterna 500", "电影卷", 0.035f),
        stock("eternavivid500", "Eterna Vivid 500", "电影卷", 0.035f),
        stock("f64d", "F-64D", "电影卷", 0.025f),
        stock("aerocolor2460", "Aerocolor IV 2460", "电影卷", 0.085f),
        stock("provia100f", "Provia 100F", "反转片 · 富士", 0.080f),
        stock("velvia50", "Velvia 50", "反转片 · 富士", 0.090f),
        stock("astia100f", "Astia 100F", "反转片 · 富士", 0.070f),
        stock("ektachromee100", "Ektachrome E100", "反转片 · 柯达", 0.080f),
        stock("kodachrome25", "Kodachrome 25", "反转片 · 柯达", 0.090f),
        stock("kodachrome64", "Kodachrome 64", "反转片 · 柯达", 0.100f),
        stock("kodachrome200", "Kodachrome 200", "反转片 · 柯达", 0.160f),
        stock("agfachrome50", "Agfachrome RSX II 50", "反转片 · 爱克发", 0.100f),
        stock("agfachrome100", "Agfachrome RSX II 100", "反转片 · 爱克发", 0.100f),
        stock("agfachrome200", "Agfachrome RSX II 200", "反转片 · 爱克发", 0.120f),
        stock("lomochromemetropolis", "LomoChrome Metropolis", "色彩实验", 0.110f),
        stock("lomochromepurple", "LomoChrome Purple", "色彩实验", 0.100f),
        stock("lomochrometurquoise", "LomoChrome Turquoise", "色彩实验", 0.120f),
        stock("acros100", "Acros 100 II", "黑白胶片", 0.070f),
        stock("trix400", "Tri-X 400", "黑白胶片", 0.170f),
        stock("tmax100", "T-MAX 100", "黑白胶片", 0.080f),
        stock("doublex5222", "Double-X 5222", "黑白胶片", 0.140f),
        stock("hp5plus400", "HP5 Plus 400", "黑白胶片", 0.160f),
        stock("fp4plus125", "FP4 Plus 125", "黑白胶片", 0.100f),
        stock("delta3200", "Delta 3200", "黑白胶片", 0.190f),
        stock("instaxmini", "拍立得", "拍立得", 0.130f),
    )
}

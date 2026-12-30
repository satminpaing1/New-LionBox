package com.v2ray.ang.core

/**
 * Egress locations the Extra security picker offers for Psiphon.
 *
 * The list mirrors the regions Psiphon itself reports as available for egress
 * (`onAvailableEgressRegions`); a code that is not listed here would only leave
 * the tunnel retrying entry servers, so it is treated as Auto. Codes are
 * ISO 3166-1 alpha-2 as Psiphon expects them in `EgressRegion`.
 */
object PsiphonRegions {

    data class Region(val code: String, val name: String)

    /** English country names are proper nouns and stay untranslated in every locale. */
    val all: List<Region> = listOf(
        Region("AU", "Australia"),
        Region("AT", "Austria"),
        Region("BE", "Belgium"),
        Region("CA", "Canada"),
        Region("CZ", "Czechia"),
        Region("DK", "Denmark"),
        Region("FI", "Finland"),
        Region("FR", "France"),
        Region("DE", "Germany"),
        Region("IN", "India"),
        Region("ID", "Indonesia"),
        Region("IE", "Ireland"),
        Region("IT", "Italy"),
        Region("JP", "Japan"),
        Region("LT", "Lithuania"),
        Region("NL", "Netherlands"),
        Region("NO", "Norway"),
        Region("PL", "Poland"),
        Region("RO", "Romania"),
        Region("RS", "Serbia"),
        Region("SG", "Singapore"),
        Region("ES", "Spain"),
        Region("SE", "Sweden"),
        Region("CH", "Switzerland"),
        Region("GB", "United Kingdom"),
        Region("US", "United States"),
    )

    private val byCode: Map<String, Region> = all.associateBy { it.code }

    /** Empty string means Auto: Psiphon picks its best-performing exit itself. */
    const val AUTO: String = ""

    /** Returns [code] when it is a region Psiphon can actually exit from, otherwise [AUTO]. */
    fun normalize(code: String?): String {
        val key = code?.trim()?.uppercase() ?: return AUTO
        return if (key in byCode) key else AUTO
    }

    fun nameOf(code: String?): String? = byCode[code?.trim()?.uppercase()]?.name
}

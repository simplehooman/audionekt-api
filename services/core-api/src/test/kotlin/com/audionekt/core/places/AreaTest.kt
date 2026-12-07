package com.audionekt.core.places

import com.audionekt.core.places.api.Area
import com.audionekt.core.places.api.AreaParams
import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.Neighborhood
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class AreaTest {
    private val logan = Neighborhood(UUID.randomUUID(), "chicago", "logan-square", "Logan Square", byteArrayOf(1))

    private fun parse(params: AreaParams) = Area.parse(params) { slug, _ -> logan.takeIf { slug == it.slug } }

    private fun rejects(
        parameter: String,
        params: AreaParams,
    ) = assertEquals(parameter, assertThrows<InvalidParameterException> { parse(params) }.parameter)

    @Test
    fun `parses each area`() {
        assertNull(parse(AreaParams()))
        assertEquals(Area.Near(LatLng(41.9, -87.7), 500), parse(AreaParams(near = "41.9, -87.7", radiusM = 500)))
        assertEquals(Area.Box(-87.8, 41.8, -87.6, 42.0), parse(AreaParams(bbox = "-87.8,41.8,-87.6,42.0")))
        assertIs<Area.InNeighborhood>(parse(AreaParams(neighborhood = "logan-square", metro = "chicago")))
    }

    @Test
    fun `rejects bad areas`() {
        rejects("near", AreaParams(near = "41.9", radiusM = 5))
        rejects("near", AreaParams(near = "91,0", radiusM = 5))
        rejects("near", AreaParams(near = "0,181", radiusM = 5))
        rejects("near", AreaParams(near = "a,b", radiusM = 5))
        rejects("radius_m", AreaParams(near = "41.9,-87.7"))
        rejects("radius_m", AreaParams(near = "41.9,-87.7", radiusM = 50_001))
        rejects("radius_m", AreaParams(near = "41.9,-87.7", radiusM = 0))
        rejects("radius_m", AreaParams(radiusM = 5))
        rejects("bbox", AreaParams(bbox = "-87.6,41.8,-87.8,42.0"))
        rejects("bbox", AreaParams(bbox = "-87.8,41.8,-87.6"))
        rejects("bbox", AreaParams(bbox = "-87.8,-91,-87.6,42"))
        rejects("bbox", AreaParams(near = "41.9,-87.7", radiusM = 5, bbox = "-87.8,41.8,-87.6,42.0"))
        rejects("neighborhood", AreaParams(neighborhood = "atlantis"))
        rejects("metro", AreaParams(metro = "chicago"))
    }

    @Test
    fun `area SQL binds prefixed parameters`() {
        val params = mutableMapOf<String, Any>()
        val near = Area.Near(LatLng(41.9, -87.7), 500)
        assertEquals(
            "ST_DWithin(v.location, ST_SetSRID(ST_MakePoint(:area_lng, :area_lat), 4326)::geography, :area_radius)",
            near.condition("v.location", params),
        )
        assertEquals(mapOf<String, Any>("area_radius" to 500, "area_lat" to 41.9, "area_lng" to -87.7), params)
    }

    @Test
    fun `cursor round-trips and is tied to its sort`() {
        val id = UUID.randomUUID()
        val encoded = Cursor("name", "Reckless | Records", id).encode()
        assertEquals(Cursor("name", "Reckless | Records", id), Cursor.decode(encoded, "name"))
        assertNull(Cursor.decode(null, "name"))
        assertThrows<InvalidParameterException> { Cursor.decode(encoded, "distance") }
        assertThrows<InvalidParameterException> { Cursor.decode("not a cursor!", "name") }
        assertThrows<InvalidParameterException> { Cursor.decode(Cursor("name", "x", id).encode().dropLast(4), "name") }
    }

    @Test
    fun `limit defaults to 50 and allows 1 to 200`() {
        assertEquals(50, Limit.of(null))
        assertEquals(200, Limit.of(200))
        assertThrows<InvalidParameterException> { Limit.of(0) }
        assertThrows<InvalidParameterException> { Limit.of(201) }
    }
}

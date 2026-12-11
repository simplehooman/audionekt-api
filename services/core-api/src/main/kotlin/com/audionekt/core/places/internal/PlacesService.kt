package com.audionekt.core.places.internal

import com.audionekt.core.places.api.Area
import com.audionekt.core.places.api.AreaParams
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.MetroRef
import com.audionekt.core.places.api.Neighborhood
import com.audionekt.core.places.api.PlacesApi
import org.springframework.stereotype.Service
import java.util.UUID

/** Internal implementation of [PlacesApi] backed by [PlacesRepository]. */
@Service
class PlacesService(
    /** Repository used to look up neighborhoods. */
    private val repository: PlacesRepository,
) : PlacesApi {
    override fun findNeighborhood(
        slug: String,
        metroSlug: String?,
    ): Neighborhood? {
        val found = repository.findNeighborhoods(slug, metroSlug)
        if (found.size > 1) {
            throw InvalidParameterException("neighborhood", "'$slug' exists in ${found.size} metros; add metro=<slug>")
        }
        return found.singleOrNull()
    }

    override fun resolveArea(params: AreaParams): Area? = Area.parse(params, ::findNeighborhood)

    override fun metroContaining(point: LatLng): MetroRef? = repository.metroContaining(point)

    override fun existingPlaceIds(ids: Collection<UUID>): Set<UUID> = if (ids.isEmpty()) emptySet() else repository.existingPlaceIds(ids)
}

package com.supercontacts.app.api

import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.data.repository.PeoplePhotoBinding

/** Bind a staged synthetic avatar using the regular People photo store. */
object ReviewPhotos {
    suspend fun attach(db: PersonalHubDatabase, id: Long) = PeoplePhotoBinding.attach(db, id)
}

package com.dar_hav_projects.messenger

import android.app.Application
import androidx.room.Room
import com.dar_hav_projects.messenger.db.MainDb
import com.dar_hav_projects.messenger.db.MessagesDAO
import com.dar_hav_projects.messenger.di.AppComponent
import com.dar_hav_projects.messenger.di.ContextModule
import com.dar_hav_projects.messenger.di.DaggerAppComponent
import com.dar_hav_projects.messenger.di.MessagesRepositoryModule
import com.dar_hav_projects.messenger.di.NetworkActionsModule
import com.dar_hav_projects.messenger.session.AndroidSessionSignalSource
import com.dar_hav_projects.messenger.session.FirebaseSessionTransport
import com.dar_hav_projects.messenger.session.FirebasePlayIntegrityAttestor
import com.dar_hav_projects.messenger.session.SessionController
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings
import com.google.firebase.functions.FirebaseFunctions

class MessengerApp : Application() {

    lateinit var appComponent: AppComponent
    lateinit var database: MainDb
    lateinit var messagesDao: MessagesDAO
    lateinit var sessions: SessionController
        private set

    override fun onCreate() {
        super.onCreate()

        val firestore = FirebaseFirestore.getInstance()
        firestore.firestoreSettings = FirebaseFirestoreSettings.Builder()
            .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build())
            .build()
        sessions = SessionController(
            FirebaseSessionTransport(FirebaseAuth.getInstance(), firestore),
            deviceSignalSource = AndroidSessionSignalSource(applicationContext),
            integrityAttestor = FirebasePlayIntegrityAttestor(
                applicationContext,
                FirebaseFunctions.getInstance(),
                BuildConfig.PLAY_INTEGRITY_CLOUD_PROJECT_NUMBER.toLongOrNull() ?: 0L,
            ),
        )

        database = Room.databaseBuilder(
            applicationContext,
            MainDb::class.java,
            "main_db"
        ).addMigrations(MainDb.MIGRATION_1_2, MainDb.MIGRATION_2_3).build()

        messagesDao = database.listItemDao

        appComponent = DaggerAppComponent
            .builder()
            .messagesRepositoryModule(MessagesRepositoryModule(messagesDao))
            .networkActionsModule(NetworkActionsModule(applicationContext))
            .contextModule(ContextModule(this))
            .build()

    }
}

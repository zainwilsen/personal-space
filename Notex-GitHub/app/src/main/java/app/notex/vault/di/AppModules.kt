package app.notex.vault.di

import app.notex.vault.core.common.SystemTimeProvider
import app.notex.vault.core.common.TimeProvider
import app.notex.vault.data.repository.NotexRepositoryImpl
import app.notex.vault.data.sync.DriveRemoteDataSource
import app.notex.vault.data.sync.OkHttpDriveRemoteDataSource
import app.notex.vault.domain.repository.NotexRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AppBindingsModule {

    @Binds
    @Singleton
    abstract fun bindTimeProvider(impl: SystemTimeProvider): TimeProvider

    @Binds
    @Singleton
    abstract fun bindDriveRemoteDataSource(impl: OkHttpDriveRemoteDataSource): DriveRemoteDataSource

    @Binds
    @Singleton
    abstract fun bindNotexRepository(impl: NotexRepositoryImpl): NotexRepository
}

package zed.rainxch.details.data.di

import org.koin.core.module.Module
import org.koin.dsl.module
import zed.rainxch.core.data.network.TranslationClientProvider
import zed.rainxch.details.data.translation.GoogleHttpTransport
import zed.rainxch.details.data.translation.KtorGoogleHttpTransport

actual val detailsPlatformModule: Module =
    module {
        single<GoogleHttpTransport> {
            KtorGoogleHttpTransport(httpClient = { get<TranslationClientProvider>().client })
        }
    }

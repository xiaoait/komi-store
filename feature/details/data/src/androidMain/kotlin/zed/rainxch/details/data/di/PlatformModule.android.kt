package zed.rainxch.details.data.di

import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module
import zed.rainxch.details.data.translation.CronetGoogleHttpTransport
import zed.rainxch.details.data.translation.GoogleHttpTransport
import zed.rainxch.details.data.translation.WebViewGoogleHttpTransport

actual val detailsPlatformModule: Module =
    module {
        single<GoogleHttpTransport> {
            WebViewGoogleHttpTransport(
                context = androidContext(),
                fallback = CronetGoogleHttpTransport(context = androidContext()),
            )
        }
    }

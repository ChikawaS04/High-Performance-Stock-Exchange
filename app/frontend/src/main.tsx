import '@fontsource/ibm-plex-sans/400.css'
import '@fontsource/ibm-plex-sans/600.css'
import '@fontsource/ibm-plex-sans/700.css'
import '@fontsource/ibm-plex-mono/400.css'
import '@fontsource/ibm-plex-mono/400-italic.css'
import '@fontsource/ibm-plex-mono/500.css'
import '@fontsource/ibm-plex-mono/600.css'
import '@fontsource/ibm-plex-mono/700.css'

import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router-dom'
import App from './App'
import { initSettings } from './settings/persist'
import { applyStoredTheme } from './settings/theme'

// Persisted settings housekeeping (UI polish D10): move the legacy header key into
// the namespace and drop keys from unknown versions, before any panel reads one.
initSettings()

// The stored theme goes on <html> before the first render (P21-5), so the app never
// paints in the wrong theme. index.html sets it earlier still, for the empty page.
applyStoredTheme()

const rootElement = document.getElementById('root')
if (!rootElement) {
    throw new Error('Root element #root not found in index.html')
}

createRoot(rootElement).render(
    <StrictMode>
        <BrowserRouter>
            <App />
        </BrowserRouter>
    </StrictMode>,
)
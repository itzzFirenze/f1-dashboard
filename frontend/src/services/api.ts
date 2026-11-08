import axios, { AxiosError, InternalAxiosRequestConfig } from 'axios';

const resolveBaseUrl = (): string => {
   const envUrl = (import.meta.env.VITE_API_URL as string | undefined)?.trim();
   if (!envUrl) {
      return '/api';
   }
   const normalized = envUrl.replace(/\/+$/, '');
   return normalized.endsWith('/api') ? normalized : `${normalized}/api`;
};

const api = axios.create({
   baseURL: resolveBaseUrl(),
   timeout: 60000, // 60s timeout to accommodate Render free-tier cold starts
   headers: { 'Content-Type': 'application/json' },
});

interface RetryConfig extends InternalAxiosRequestConfig {
   _retryCount?: number;
}

// Response interceptor with auto-retry for cold starts & network hiccups
api.interceptors.response.use(
   (response) => response,
   async (error: AxiosError) => {
      const config = error.config as RetryConfig | undefined;
      const status = error.response?.status;
      const isNetworkOrTimeout = !status || error.code === 'ECONNABORTED' || error.message.includes('Network Error');
      const isIdempotent = config?.method?.toLowerCase() === 'get';

      // Auto-retry up to 2 times for GET requests on cold-start / network timeouts
      if (config && isIdempotent && isNetworkOrTimeout) {
         config._retryCount = config._retryCount || 0;
         if (config._retryCount < 2) {
            config._retryCount += 1;
            const delay = config._retryCount * 2500; // 2.5s, 5s
            console.warn(`[API] Network error or cold start detected. Retrying attempt ${config._retryCount}/2 in ${delay}ms...`);
            await new Promise((resolve) => setTimeout(resolve, delay));
            return api(config);
         }
      }

      if (import.meta.env.DEV) {
         console.error('API Error:', status, (error.response?.data as { message?: string })?.message || error.message);
      } else {
         console.error(
            'API request failed with status:',
            status || 'network error',
            isNetworkOrTimeout ? '(Render backend may be waking up from sleep or CORS restriction)' : ''
         );
      }
      return Promise.reject(error);
   }
);

export default api;

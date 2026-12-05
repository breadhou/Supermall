class ApiError extends Error {
  constructor(message, status, code, retryAfter = 0) {
    super(message);
    this.status = status;
    this.code = code;
    this.retryAfter = retryAfter;
  }
}

function retryDelay(value) {
  if (value && /^\d+$/.test(value)) return Number(value) * 1_000;
  const retryAt = Date.parse(value);
  return Number.isFinite(retryAt) ? Math.max(0, retryAt - Date.now()) : 1_000;
}

function parseResult(text) {
  try {
    return JSON.parse(text, (key, value, context) => {
      if (key !== 'orderId' || typeof value !== 'number') return value;
      return context?.source ?? (Number.isSafeInteger(value) ? String(value) : null);
    });
  } catch {
    return null;
  }
}

export function createMallApi(origin = '') {
  async function request(path, { token, method = 'GET', body, signal } = {}) {
    const headers = { Accept: 'application/json' };
    if (token) headers.Authorization = `Bearer ${token}`;
    if (body) headers['Content-Type'] = 'application/json';

    const timeout = AbortSignal.timeout(8_000);
    const requestSignal = signal ? AbortSignal.any([timeout, signal]) : timeout;
    let response;
    let result;
    try {
      response = await fetch(`${origin}${path}`, {
        method, headers, body: body && JSON.stringify(body), signal: requestSignal,
      });
      result = parseResult(await response.text());
    } catch (error) {
      if (signal?.aborted) throw error;
      throw new ApiError('暂时无法连接商城，请稍后再试。', 0);
    }

    if (response.status === 429) {
      throw new ApiError('当前请求较多，请稍后再试。', 429, result?.code,
        retryDelay(response.headers.get('Retry-After')));
    }
    if (!response.ok || result?.code !== 0) {
      throw new ApiError(result?.message || '商城暂时无法处理该请求。',
        response.status, result?.code);
    }
    return result.data;
  }

  return {
    authenticate(mode, body, signal) {
      return request(`/api/auth/${mode}`, { method: 'POST', body, signal });
    },
    addresses(token, signal) {
      return request('/api/user/address', { token, signal });
    },
    addAddress(body, token, signal) {
      return request('/api/user/address', { method: 'POST', token, body, signal });
    },
    countdown(itemId, token, signal) {
      return request(`/api/seckill/${itemId}/countdown`, { token, signal });
    },
    async purchase(itemId, token, signal) {
      const options = { method: 'POST', token, signal };
      const path = await request(`/api/seckill/${itemId}/path`, options);
      try {
        return await request(`/api/seckill/${itemId}/${encodeURIComponent(path)}`, options);
      } catch (error) {
        if (error.code === 60001 || error.status === 0 || error.status >= 500) {
          return { status: 'UNCONFIRMED' };
        }
        throw error;
      }
    },
    result(itemId, token, signal) {
      return request(`/api/seckill/result/${itemId}`, { token, signal });
    },
  };
}

export const mallApi = createMallApi();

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

function shouldPreserveId(key, value, source) {
  if (typeof value !== 'number') return false;
  if (key === 'id' || key.endsWith('Id')) return true;
  if (typeof source === 'string' && /^\d{16,}$/.test(source)) return true;
  return Number.isInteger(value) && !Number.isSafeInteger(value);
}

function parseResult(text) {
  try {
    return JSON.parse(text, (key, value, context) => {
      if (!shouldPreserveId(key, value, context?.source)) return value;
      return context?.source ?? (Number.isSafeInteger(value) ? String(value) : null);
    });
  } catch {
    return null;
  }
}

function buildQuery(params = {}) {
  const query = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') {
      query.set(key, String(value));
    }
  }
  const text = query.toString();
  return text ? `?${text}` : '';
}

export function createMallApi(origin = '') {
  async function request(path, { token, method = 'GET', body, signal } = {}) {
    const headers = { Accept: 'application/json' };
    if (token) headers.Authorization = `Bearer ${token}`;
    if (body !== undefined) headers['Content-Type'] = 'application/json';

    const timeout = AbortSignal.timeout(10_000);
    const requestSignal = signal ? AbortSignal.any([timeout, signal]) : timeout;
    let response;
    let result;
    try {
      response = await fetch(`${origin}${path}`, {
        method,
        headers,
        body: body !== undefined ? JSON.stringify(body) : undefined,
        signal: requestSignal,
      });
      result = parseResult(await response.text());
    } catch (error) {
      if (signal?.aborted) throw error;
      throw new ApiError('暂时无法连接商城，请稍后再试。', 0);
    }

    if (response.status === 429) {
      throw new ApiError(
        '当前请求较多，请稍后再试。',
        429,
        result?.code,
        retryDelay(response.headers.get('Retry-After')),
      );
    }
    if (!response.ok || result?.code !== 0) {
      throw new ApiError(
        result?.message || '商城暂时无法处理该请求。',
        response.status,
        result?.code,
      );
    }
    return result.data;
  }

  return {
    // Auth
    authenticate(mode, body, signal) {
      return request(`/api/auth/${mode}`, { method: 'POST', body, signal });
    },
    refreshAuth(token, signal) {
      return request('/api/auth/refresh', { token, signal });
    },

    // Addresses
    addresses(token, signal) {
      return request('/api/user/address', { token, signal });
    },
    addAddress(body, token, signal) {
      return request('/api/user/address', { method: 'POST', token, body, signal });
    },
    updateAddress(id, body, token, signal) {
      return request(`/api/user/address/${encodeURIComponent(id)}`, {
        method: 'PUT', token, body, signal,
      });
    },
    deleteAddress(id, token, signal) {
      return request(`/api/user/address/${encodeURIComponent(id)}`, {
        method: 'DELETE', token, signal,
      });
    },

    // Catalog
    categories(token, signal) {
      return request('/api/categories', { token, signal });
    },
    products(params, token, signal) {
      return request(`/api/products${buildQuery(params)}`, { token, signal });
    },
    productDetail(id, token, signal) {
      return request(`/api/products/${encodeURIComponent(id)}`, { token, signal });
    },
    productReviews(id, token, signal) {
      return request(`/api/products/${encodeURIComponent(id)}/reviews`, { token, signal });
    },
    skuDetail(id, token, signal) {
      return request(`/api/skus/${encodeURIComponent(id)}`, { token, signal });
    },

    // Cart
    cartItems(token, signal) {
      return request('/api/cart', { token, signal });
    },
    addCartItem(body, token, signal) {
      return request('/api/cart', { method: 'POST', token, body, signal });
    },
    updateCartItem(id, quantity, token, signal) {
      return request(`/api/cart/${encodeURIComponent(id)}`, {
        method: 'PUT', token, body: { quantity }, signal,
      });
    },
    deleteCartItem(id, token, signal) {
      return request(`/api/cart/${encodeURIComponent(id)}`, {
        method: 'DELETE', token, signal,
      });
    },
    clearCart(token, signal) {
      return request('/api/cart', { method: 'DELETE', token, signal });
    },

    // Coupons
    coupons(token, signal) {
      return request('/api/coupons', { token, signal });
    },
    receiveCoupon(couponId, token, signal) {
      return request(`/api/coupons/${encodeURIComponent(couponId)}/receive`, {
        method: 'POST', token, signal,
      });
    },
    userCoupons(status, token, signal) {
      return request(`/api/user/coupons${buildQuery({ status })}`, { token, signal });
    },

    // Orders, payment, logistics, refund
    createOrder(body, token, signal) {
      return request('/api/orders', { method: 'POST', token, body, signal });
    },
    orders(params, token, signal) {
      return request(`/api/orders${buildQuery(params)}`, { token, signal });
    },
    orderDetail(id, token, signal) {
      return request(`/api/orders/${encodeURIComponent(id)}`, { token, signal });
    },
    cancelOrder(id, token, signal) {
      return request(`/api/orders/${encodeURIComponent(id)}/cancel`, {
        method: 'PUT', token, signal,
      });
    },
    confirmReceipt(id, token, signal) {
      return request(`/api/orders/${encodeURIComponent(id)}/receive`, {
        method: 'PUT', token, signal,
      });
    },
    payOrder(orderId, token, signal) {
      return request(`/api/orders/${encodeURIComponent(orderId)}/pay`, {
        method: 'POST', token, signal,
      });
    },
    paymentInfo(orderId, token, signal) {
      return request(`/api/orders/${encodeURIComponent(orderId)}/payment`, { token, signal });
    },
    logisticsInfo(orderId, token, signal) {
      return request(`/api/orders/${encodeURIComponent(orderId)}/logistics`, { token, signal });
    },
    refundEligibility(orderId, token, signal) {
      return request(`/api/orders/${encodeURIComponent(orderId)}/refund-eligibility`, {
        token, signal,
      });
    },
    requestRefund(orderId, reason, token, signal) {
      return request(`/api/orders/${encodeURIComponent(orderId)}/refund`, {
        method: 'POST', token, body: { reason }, signal,
      });
    },

    // Seckill
    countdown(itemId, token, signal) {
      return request(`/api/seckill/${encodeURIComponent(itemId)}/countdown`, { token, signal });
    },
    async purchase(itemId, token, signal) {
      const options = { method: 'POST', token, signal };
      const encodedItemId = encodeURIComponent(itemId);
      const path = await request(`/api/seckill/${encodedItemId}/path`, options);
      try {
        return await request(`/api/seckill/${encodedItemId}/${encodeURIComponent(path)}`, options);
      } catch (error) {
        if (error.code === 60001 || error.status === 0 || error.status >= 500) {
          return { status: 'UNCONFIRMED' };
        }
        throw error;
      }
    },
    result(itemId, token, signal) {
      return request(`/api/seckill/result/${encodeURIComponent(itemId)}`, { token, signal });
    },
  };
}

export const mallApi = createMallApi();

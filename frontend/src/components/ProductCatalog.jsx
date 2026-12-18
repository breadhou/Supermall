import { useEffect, useMemo, useState } from 'react';
import { flattenCategories, formatDateTime, formatPrice, parseSpecs } from '../format.js';
import { mallApi } from '../mall-api.js';

function ProductThumb({ src, name }) {
  const [broken, setBroken] = useState(false);
  if (!src || broken) {
    const initial = (name || 'S').trim().slice(0, 1).toUpperCase();
    return (
      <div className="thumb-fallback" aria-hidden="true">
        <span>{initial}</span>
      </div>
    );
  }
  return <img src={src} alt={name} loading="lazy" onError={() => setBroken(true)} />;
}

function ProductDetailModal({
  productId,
  token,
  onClose,
  onAddToCart,
  onBuyNow,
  onAuthError,
}) {
  const [product, setProduct] = useState(null);
  const [reviews, setReviews] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [selectedSkuId, setSelectedSkuId] = useState('');
  const [quantity, setQuantity] = useState(1);
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setLoading(true);
    setError('');
    Promise.all([
      mallApi.productDetail(productId, token, signal),
      mallApi.productReviews(productId, token, signal).catch(() => []),
    ]).then(([detail, reviewList]) => {
      if (signal.aborted) return;
      setProduct(detail);
      setReviews(Array.isArray(reviewList) ? reviewList : []);
      const firstAvailable = detail?.skus?.find((sku) => sku.stock > 0) || detail?.skus?.[0];
      setSelectedSkuId(firstAvailable ? String(firstAvailable.id) : '');
    }).catch((err) => {
      if (!signal.aborted && !onAuthError(err)) setError(err.message);
    }).finally(() => {
      if (!signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [productId, token, onAuthError]);

  useEffect(() => {
    function onKeyDown(event) {
      if (event.key === 'Escape') onClose();
    }
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onClose]);

  const activeSku = useMemo(
    () => product?.skus?.find((sku) => String(sku.id) === selectedSkuId) || null,
    [product, selectedSkuId],
  );

  const maxQty = activeSku ? Math.max(1, Math.min(999, activeSku.stock || 0)) : 1;

  async function handleAdd(goCheckout) {
    if (!activeSku || busy || activeSku.stock <= 0) return;
    setBusy(true);
    setFeedback('');
    try {
      await onAddToCart(activeSku.id, quantity);
      if (goCheckout) {
        onClose();
        onBuyNow();
      } else {
        setFeedback('已加入购物车，可随时在右上角结算。');
      }
    } catch (err) {
      setFeedback(err.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="modal-backdrop" role="presentation" onClick={(e) => {
      if (e.target === e.currentTarget) onClose();
    }}>
      <div className="modal-sheet wide" role="dialog" aria-modal="true" aria-labelledby="product-modal-title">
        <div className="modal-head">
          <h2 id="product-modal-title">{product?.name || '商品详情'}</h2>
          <button type="button" className="text-button" onClick={onClose}>关闭</button>
        </div>

        {loading ? (
          <p className="empty-state">正在加载商品与规格信息…</p>
        ) : error ? (
          <p className="notice error" role="alert">{error}</p>
        ) : product ? (
          <div className="detail-body">
            <div className="detail-grid">
              <div className="detail-media">
                <ProductThumb src={activeSku?.image || product.mainImage} name={product.name} />
              </div>

              <div className="detail-info">
                <p className="detail-price tabular">
                  {formatPrice(activeSku ? activeSku.price : product.minPrice)}
                </p>
                {product.description && <p className="muted">{product.description}</p>}

                {Array.isArray(product.skus) && product.skus.length > 0 ? (
                  <div className="sku-block">
                    <span className="field-label">选择规格</span>
                    <div className="sku-options" role="radiogroup" aria-label="商品规格">
                      {product.skus.map((sku) => {
                        const isSelected = String(sku.id) === selectedSkuId;
                        const soldOut = !sku.stock || sku.stock <= 0;
                        return (
                          <label
                            key={sku.id}
                            className={`sku-option${isSelected ? ' selected' : ''}${soldOut ? ' disabled' : ''}`}
                          >
                            <input
                              type="radio"
                              name="sku"
                              value={sku.id}
                              checked={isSelected}
                              disabled={soldOut}
                              onChange={() => {
                                setSelectedSkuId(String(sku.id));
                                setQuantity(1);
                                setFeedback('');
                              }}
                            />
                            <span>{parseSpecs(sku.specs)}</span>
                            <span className="tabular">{formatPrice(sku.price)}</span>
                          </label>
                        );
                      })}
                    </div>
                  </div>
                ) : (
                  <p className="muted">该商品暂未配置可售规格。</p>
                )}

                {activeSku && (
                  <div className="qty-row">
                    <span className="field-label">购买数量</span>
                    <div className="stepper">
                      <button
                        type="button"
                        aria-label="减少数量"
                        disabled={quantity <= 1}
                        onClick={() => setQuantity((q) => Math.max(1, q - 1))}
                      >
                        -
                      </button>
                      <span className="tabular">{quantity}</span>
                      <button
                        type="button"
                        aria-label="增加数量"
                        disabled={quantity >= maxQty}
                        onClick={() => setQuantity((q) => Math.min(maxQty, q + 1))}
                      >
                        +
                      </button>
                    </div>
                    <span className="muted tabular">库存 {activeSku.stock} 件</span>
                  </div>
                )}

                {feedback && (
                  <p className={feedback.includes('已加入') ? 'notice success' : 'notice error'} role="status">
                    {feedback}
                  </p>
                )}

                <div className="form-actions">
                  <button
                    type="button"
                    className="button primary"
                    disabled={!activeSku || activeSku.stock <= 0 || busy}
                    onClick={() => handleAdd(false)}
                  >
                    {busy ? '处理中…' : activeSku?.stock > 0 ? '加入购物车' : '暂时缺货'}
                  </button>
                  {activeSku?.stock > 0 && (
                    <button
                      type="button"
                      className="text-button"
                      disabled={busy}
                      onClick={() => handleAdd(true)}
                    >
                      加入并去结算
                    </button>
                  )}
                </div>
              </div>
            </div>

            <div className="reviews-block">
              <h3>用户评价（{reviews.length}）</h3>
              {reviews.length === 0 ? (
                <p className="muted">暂无商品评价。</p>
              ) : (
                <ul className="review-list">
                  {reviews.map((review) => (
                    <li key={review.id} className="review-row">
                      <div className="review-meta">
                        <strong className="tabular">{'★'.repeat(Math.max(1, Math.min(5, review.rating || 5)))}</strong>
                        <span className="muted tabular">{formatDateTime(review.createdAt)}</span>
                      </div>
                      <p>{review.content || '用户默认好评。'}</p>
                    </li>
                  ))}
                </ul>
              )}
            </div>
          </div>
        ) : null}
      </div>
    </div>
  );
}

export function ProductCatalog({
  token,
  onAddToCart,
  onOpenCart,
  onAuthError,
}) {
  const [categories, setCategories] = useState([]);
  const [selectedCategory, setSelectedCategory] = useState('');
  const [keyword, setKeyword] = useState('');
  const [searchInput, setSearchInput] = useState('');
  const [pageNum, setPageNum] = useState(1);
  const [pageData, setPageData] = useState({ records: [], total: 0, pages: 1 });
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [activeProductId, setActiveProductId] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    mallApi.categories(token, controller.signal)
      .then((tree) => {
        if (!controller.signal.aborted) setCategories(flattenCategories(tree));
      })
      .catch((err) => {
        if (!controller.signal.aborted) onAuthError(err);
      });
    return () => controller.abort();
  }, [token, onAuthError]);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    mallApi.products(
      {
        pageNum,
        pageSize: 12,
        categoryId: selectedCategory || undefined,
        keyword: keyword || undefined,
      },
      token,
      controller.signal,
    ).then((data) => {
      if (controller.signal.aborted) return;
      setPageData({
        records: Array.isArray(data?.records) ? data.records : [],
        total: Number(data?.total || 0),
        pages: Math.max(1, Number(data?.pages || 1)),
      });
    }).catch((err) => {
      if (!controller.signal.aborted && !onAuthError(err)) setError(err.message);
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [token, pageNum, selectedCategory, keyword, onAuthError]);

  function handleSearch(event) {
    event.preventDefault();
    setPageNum(1);
    setKeyword(searchInput.trim());
  }

  return (
    <section className="surface-section" id="catalog" aria-labelledby="catalog-title">
      <div className="section-head">
        <div>
          <h2 id="catalog-title">精选商品</h2>
          <p className="muted tabular">共 {pageData.total} 件在售商品，支持按分类与关键词实时检索。</p>
        </div>
        <form className="search-bar" onSubmit={handleSearch}>
          <input
            type="search"
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
            placeholder="搜索商品名称或关键词"
            aria-label="搜索商品"
          />
          <button className="button secondary" type="submit">搜索</button>
        </form>
      </div>

      {categories.length > 0 && (
        <div className="filter-bar">
          <div className="segmented scroll-x" role="tablist" aria-label="商品分类">
            <button
              type="button"
              role="tab"
              aria-selected={selectedCategory === ''}
              className={selectedCategory === '' ? 'active' : ''}
              onClick={() => { setSelectedCategory(''); setPageNum(1); }}
            >
              全部分类
            </button>
            {categories.map((cat) => (
              <button
                key={cat.id}
                type="button"
                role="tab"
                aria-selected={selectedCategory === cat.id}
                className={selectedCategory === cat.id ? 'active' : ''}
                onClick={() => { setSelectedCategory(cat.id); setPageNum(1); }}
              >
                {cat.name}
              </button>
            ))}
          </div>
          {keyword && (
            <button
              type="button"
              className="text-button"
              onClick={() => { setSearchInput(''); setKeyword(''); setPageNum(1); }}
            >
              清除关键词「{keyword}」
            </button>
          )}
        </div>
      )}

      {error && <p className="notice error" role="alert">{error}</p>}

      {loading && pageData.records.length === 0 ? (
        <p className="empty-state">正在加载在售商品…</p>
      ) : pageData.records.length === 0 ? (
        <div className="empty-state">
          <strong>暂无符合条件的商品</strong>
          <p>请切换商品分类或清空搜索关键词后重试。</p>
        </div>
      ) : (
        <>
          <div className="product-grid">
            {pageData.records.map((item) => (
              <article
                key={item.id}
                className="product-item"
                onClick={() => setActiveProductId(String(item.id))}
              >
                <div className="product-media">
                  <ProductThumb src={item.mainImage} name={item.name} />
                </div>
                <div className="product-copy">
                  <h3>{item.name}</h3>
                  <p className="muted line-clamp-2">{item.description || '点击查看详细规格、实时库存与用户评价。'}</p>
                  <div className="product-foot">
                    <strong className="price-strong tabular">{formatPrice(item.minPrice)}</strong>
                    <span className="muted tabular">库存 {item.totalStock ?? 0}</span>
                  </div>
                </div>
              </article>
            ))}
          </div>

          {pageData.pages > 1 && (
            <div className="pager">
              <button
                type="button"
                className="button secondary"
                disabled={pageNum <= 1 || loading}
                onClick={() => setPageNum((p) => Math.max(1, p - 1))}
              >
                上一页
              </button>
              <span className="muted tabular">第 {pageNum} / {pageData.pages} 页</span>
              <button
                type="button"
                className="button secondary"
                disabled={pageNum >= pageData.pages || loading}
                onClick={() => setPageNum((p) => Math.min(pageData.pages, p + 1))}
              >
                下一页
              </button>
            </div>
          )}
        </>
      )}

      {activeProductId && (
        <ProductDetailModal
          productId={activeProductId}
          token={token}
          onClose={() => setActiveProductId('')}
          onAddToCart={onAddToCart}
          onBuyNow={onOpenCart}
          onAuthError={onAuthError}
        />
      )}
    </section>
  );
}

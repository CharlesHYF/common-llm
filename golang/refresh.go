// 合并同一配置下的并发模型刷新并隔离各调用者的结果
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package commonllm

import (
	"context"
	"encoding/json"
	"sync"

	"github.com/CharlesHYF/common-llm/golang/core"
)

type modelRefresh struct {
	observedAt int64
	mutex      sync.Mutex
	waiters    int
	done       chan struct{}
	cancel     context.CancelFunc
	result     []byte
	failure    error
}

func (c *CommonLlm) RefreshModels(ctx context.Context, kind, provider, scope string, values ...core.CatalogOptions) (*core.ModelCatalog, error) {
	options, err := core.ResolveCatalogOptions(kind, provider, values)
	if err != nil {
		return nil, err
	}
	if scope == "" {
		scope = "isolated"
	}
	c.mutex.RLock()
	generation := c.current
	c.mutex.RUnlock()
	key := struct {
		kind, provider, scope string
		options               core.CatalogOptions
	}{kind, provider, scope, options}
	candidate := &modelRefresh{done: make(chan struct{})}
	candidate.mutex.Lock()
	value, loaded := generation.refreshes.LoadOrStore(key, candidate)
	query := value.(*modelRefresh)
	if loaded {
		candidate.mutex.Unlock()
		query.mutex.Lock()
	} else {
		shared, cancel := context.WithCancel(context.WithoutCancel(ctx))
		query.cancel = cancel
		go func() {
			defer close(query.done)
			defer generation.refreshes.CompareAndDelete(key, query)
			defer cancel()
			result, err := c.ListModels(shared, kind, provider, scope, options)
			if err != nil {
				query.failure = err
				return
			}
			query.observedAt = result.ObservedAt
			query.result, query.failure = json.Marshal(result)
		}()
	}
	query.waiters++
	query.mutex.Unlock()
	defer func() {
		query.mutex.Lock()
		defer query.mutex.Unlock()
		query.waiters--
		if query.waiters == 0 {
			generation.refreshes.CompareAndDelete(key, query)
			query.cancel()
		}
	}()

	select {
	case <-ctx.Done():
		return nil, core.ClassifyTransportError(ctx, ctx.Err(), provider)
	case <-query.done:
	}
	if query.failure != nil {
		return nil, query.failure
	}
	c.mutex.RLock()
	defer c.mutex.RUnlock()
	if c.current != generation || c.isClosed {
		return nil, core.NewError(core.CategoryConfigInvalid, "模型刷新配置已失效", provider)
	}
	var result core.ModelCatalog
	if err := json.Unmarshal(query.result, &result); err != nil {
		return nil, core.NewError(core.CategoryInternalError, "模型刷新失败", provider)
	}
	result.Bind(generation.catalogClient(kind, provider), query.observedAt)
	return &result, nil
}

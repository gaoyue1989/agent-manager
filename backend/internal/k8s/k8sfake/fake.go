// Package k8sfake 提供基于 client-go/testing 的 k8s.Client 假实现（测试专用）。
package k8sfake

import (
	"context"
	"fmt"
	"sync/atomic"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	networkingv1 "k8s.io/api/networking/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/kubernetes/fake"

	"agent-manager/backend/internal/k8s"
)

// FakeK8s 实现 k8s.Client 接口。
type FakeK8s struct {
	cs       *fake.Clientset
	ns       string
	restarts []string // 记录 RestartDeployment 调用

	failEnsures  int32 // 剩余待注入失败的 Ensure* 次数
	failErr      error // 注入的错误（FailNextEnsure 时设置，无并发写）
	failRestarts int32 // 剩余待注入失败的 RestartDeployment 次数
}

func New() *FakeK8s { return &FakeK8s{cs: fake.NewSimpleClientset(), ns: "test"} }

func (f *FakeK8s) CS() *fake.Clientset { return f.cs }
func (f *FakeK8s) Namespace() string   { return f.ns }
func (f *FakeK8s) Restarts() []string  { return f.restarts }

// FailNextEnsure 注入后续 n 次 Ensure* 调用失败（测试 apply 失败路径）。
func (f *FakeK8s) FailNextEnsure(n int, err error) {
	atomic.StoreInt32(&f.failEnsures, int32(n))
	f.failErr = err
}

// FailNextRestart 注入后续 n 次 RestartDeployment 调用失败。
func (f *FakeK8s) FailNextRestart(n int, err error) {
	atomic.StoreInt32(&f.failRestarts, int32(n))
	f.failErr = err
}

func (f *FakeK8s) ensureErr() error {
	if atomic.AddInt32(&f.failEnsures, -1) >= 0 {
		return f.failErr
	}
	atomic.StoreInt32(&f.failEnsures, 0)
	return nil
}

func (f *FakeK8s) restartErr() error {
	if atomic.AddInt32(&f.failRestarts, -1) >= 0 {
		return f.failErr
	}
	atomic.StoreInt32(&f.failRestarts, 0)
	return nil
}

func ignoreNF(err error) error {
	if apierrors.IsNotFound(err) {
		return nil
	}
	return err
}

func (f *FakeK8s) EnsureConfigMap(cm *corev1.ConfigMap) error {
	if err := f.ensureErr(); err != nil {
		return err
	}
	old, err := f.cs.CoreV1().ConfigMaps(cm.Namespace).Get(context.TODO(), cm.Name, metav1.GetOptions{})
	if apierrors.IsNotFound(err) {
		_, err = f.cs.CoreV1().ConfigMaps(cm.Namespace).Create(context.TODO(), cm, metav1.CreateOptions{})
		return err
	}
	if err != nil {
		return err
	}
	old.Data = cm.Data
	old.Labels = cm.Labels
	_, err = f.cs.CoreV1().ConfigMaps(cm.Namespace).Update(context.TODO(), old, metav1.UpdateOptions{})
	return err
}

func (f *FakeK8s) EnsureSecret(s *corev1.Secret) error {
	if err := f.ensureErr(); err != nil {
		return err
	}
	old, err := f.cs.CoreV1().Secrets(s.Namespace).Get(context.TODO(), s.Name, metav1.GetOptions{})
	if apierrors.IsNotFound(err) {
		_, err = f.cs.CoreV1().Secrets(s.Namespace).Create(context.TODO(), s, metav1.CreateOptions{})
		return err
	}
	if err != nil {
		return err
	}
	old.Data = s.Data
	old.Labels = s.Labels
	_, err = f.cs.CoreV1().Secrets(s.Namespace).Update(context.TODO(), old, metav1.UpdateOptions{})
	return err
}

func (f *FakeK8s) EnsureDeployment(d *appsv1.Deployment) error {
	if err := f.ensureErr(); err != nil {
		return err
	}
	old, err := f.cs.AppsV1().Deployments(d.Namespace).Get(context.TODO(), d.Name, metav1.GetOptions{})
	if apierrors.IsNotFound(err) {
		_, err = f.cs.AppsV1().Deployments(d.Namespace).Create(context.TODO(), d, metav1.CreateOptions{})
		return err
	}
	if err != nil {
		return err
	}
	d.Status = old.Status
	d.Annotations = old.Annotations
	_, err = f.cs.AppsV1().Deployments(d.Namespace).Update(context.TODO(), d, metav1.UpdateOptions{})
	return err
}

func (f *FakeK8s) RestartDeployment(_ context.Context, ns, name string) error {
	if err := f.restartErr(); err != nil {
		return err
	}
	f.restarts = append(f.restarts, ns+"/"+name)
	return nil
}

func (f *FakeK8s) EnsureService(svc *corev1.Service) error {
	if err := f.ensureErr(); err != nil {
		return err
	}
	_, err := f.cs.CoreV1().Services(svc.Namespace).Get(context.TODO(), svc.Name, metav1.GetOptions{})
	if apierrors.IsNotFound(err) {
		_, err = f.cs.CoreV1().Services(svc.Namespace).Create(context.TODO(), svc, metav1.CreateOptions{})
		return err
	}
	return err
}

// EnsureIngress 语义与 RealClient.EnsureIngress（client.go）同形：不存在则创建，
// 已存在则整体覆盖 spec/annotations/labels 后更新。缺了更新分支会让"重新发布/重新
// 上线把 Ingress 刷成新形态"在测试中不可见（如 Ingress path/host 模式切换）。
func (f *FakeK8s) EnsureIngress(ing *networkingv1.Ingress) error {
	if err := f.ensureErr(); err != nil {
		return err
	}
	existing, err := f.cs.NetworkingV1().Ingresses(ing.Namespace).Get(context.TODO(), ing.Name, metav1.GetOptions{})
	if apierrors.IsNotFound(err) {
		_, err = f.cs.NetworkingV1().Ingresses(ing.Namespace).Create(context.TODO(), ing, metav1.CreateOptions{})
		return err
	}
	if err != nil {
		return err
	}
	existing.Spec = ing.Spec
	existing.Annotations = ing.Annotations
	existing.Labels = ing.Labels
	_, err = f.cs.NetworkingV1().Ingresses(ing.Namespace).Update(context.TODO(), existing, metav1.UpdateOptions{})
	return err
}

func (f *FakeK8s) DeleteDeployment(ns, name string) error {
	return ignoreNF(f.cs.AppsV1().Deployments(ns).Delete(context.TODO(), name, metav1.DeleteOptions{}))
}
func (f *FakeK8s) DeleteService(ns, name string) error {
	return ignoreNF(f.cs.CoreV1().Services(ns).Delete(context.TODO(), name, metav1.DeleteOptions{}))
}
func (f *FakeK8s) DeleteIngress(ns, name string) error {
	return ignoreNF(f.cs.NetworkingV1().Ingresses(ns).Delete(context.TODO(), name, metav1.DeleteOptions{}))
}
func (f *FakeK8s) DeleteConfigMap(ns, name string) error {
	return ignoreNF(f.cs.CoreV1().ConfigMaps(ns).Delete(context.TODO(), name, metav1.DeleteOptions{}))
}

func (f *FakeK8s) DeleteSecret(ns, name string) error {
	return ignoreNF(f.cs.CoreV1().Secrets(ns).Delete(context.TODO(), name, metav1.DeleteOptions{}))
}

func (f *FakeK8s) GetDeployment(ns, name string) (*appsv1.Deployment, error) {
	return f.cs.AppsV1().Deployments(ns).Get(context.TODO(), name, metav1.GetOptions{})
}

func (f *FakeK8s) PodStatuses(ns, labelSelector string) ([]k8s.PodInfo, error) {
	pods, err := f.cs.CoreV1().Pods(ns).List(context.TODO(), metav1.ListOptions{LabelSelector: labelSelector})
	if err != nil {
		return nil, err
	}
	var out []k8s.PodInfo
	for _, p := range pods.Items {
		out = append(out, fakePodToInfo(p))
	}
	return out, nil
}

func fakePodToInfo(p corev1.Pod) k8s.PodInfo {
	info := k8s.PodInfo{Name: p.Name, Phase: string(p.Status.Phase)}
	if len(p.Status.ContainerStatuses) > 0 {
		allReady := true
		for _, cs := range p.Status.ContainerStatuses {
			info.Restarts += cs.RestartCount
			if !cs.Ready {
				allReady = false
			}
		}
		for _, cond := range p.Status.Conditions {
			if cond.Type == corev1.PodReady {
				info.Ready = cond.Status == corev1.ConditionTrue
				return info
			}
		}
		info.Ready = allReady
		return info
	}
	for _, cond := range p.Status.Conditions {
		if cond.Type == corev1.PodReady {
			info.Ready = cond.Status == corev1.ConditionTrue
			return info
		}
	}
	info.Ready = p.Status.Phase == corev1.PodRunning
	return info
}

func (f *FakeK8s) ListPodsInNamespace(ns string) (map[string][]k8s.PodInfo, error) {
	pods, err := f.cs.CoreV1().Pods(ns).List(context.TODO(), metav1.ListOptions{LabelSelector: k8s.LabelKey})
	if err != nil {
		return nil, err
	}
	grouped := make(map[string][]k8s.PodInfo)
	for _, p := range pods.Items {
		app := p.Labels[k8s.LabelKey]
		if app == "" {
			continue
		}
		grouped[app] = append(grouped[app], fakePodToInfo(p))
	}
	return grouped, nil
}

// SetReady 将 Deployment 状态置为完整滚动更新完成。
func (f *FakeK8s) SetReady(ns, name string, replicas int32) error {
	d, err := f.cs.AppsV1().Deployments(ns).Get(context.TODO(), name, metav1.GetOptions{})
	if err != nil {
		return err
	}
	d.Status.ObservedGeneration = d.Generation
	d.Status.UpdatedReplicas = replicas
	d.Status.ReadyReplicas = replicas
	d.Status.UnavailableReplicas = 0
	_, err = f.cs.AppsV1().Deployments(ns).Update(context.TODO(), d, metav1.UpdateOptions{})
	return err
}

// MarkPodRunning 注入一个 Running Pod。
func (f *FakeK8s) MarkPodRunning(ns, name, appLabel string) {
	pod := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: ns, Labels: map[string]string{k8s.LabelKey: appLabel}},
		Status:     corev1.PodStatus{Phase: corev1.PodRunning},
	}
	_, _ = f.cs.CoreV1().Pods(ns).Create(context.TODO(), pod, metav1.CreateOptions{})
}

func (f *FakeK8s) ServiceExists(ns, name string) (bool, error) {
	_, err := f.cs.CoreV1().Services(ns).Get(context.TODO(), name, metav1.GetOptions{})
	if apierrors.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return true, nil
}

// WaitReady 轮询 fake 中的 Deployment 状态。
func (f *FakeK8s) WaitReady(ctx context.Context, ns, name string, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for {
		d, err := f.cs.AppsV1().Deployments(ns).Get(ctx, name, metav1.GetOptions{})
		if err == nil && d.Status.ReadyReplicas >= *d.Spec.Replicas {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("deployment %s/%s not ready within %s", ns, name, timeout)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

var _ k8s.Client = (*FakeK8s)(nil)

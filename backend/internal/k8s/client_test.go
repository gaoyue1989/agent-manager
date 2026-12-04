package k8s

import (
	"testing"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/kubernetes/fake"
)

func rolloutFixture() *appsv1.Deployment {
	replicas := int32(2)
	return &appsv1.Deployment{
		ObjectMeta: metav1.ObjectMeta{Name: "d", Generation: 2},
		Spec:       appsv1.DeploymentSpec{Replicas: &replicas},
		Status: appsv1.DeploymentStatus{
			ObservedGeneration: 2, UpdatedReplicas: 2, ReadyReplicas: 2, UnavailableReplicas: 0,
		},
	}
}

// 回归锁：滚动更新完成判定必须四条件齐备（世代对齐 + 新版本副本达标 + 就绪达标 + 无不可用）。
// 仅判 ReadyReplicas 会在滚动更新期间误判（旧 Pod 仍在服务），导致注册打到旧实例。
func TestRolloutComplete(t *testing.T) {
	t.Run("all conditions met", func(t *testing.T) {
		if !rolloutComplete(rolloutFixture()) {
			t.Fatal("expected complete")
		}
	})
	t.Run("generation not observed", func(t *testing.T) {
		d := rolloutFixture()
		d.Status.ObservedGeneration = 1
		if rolloutComplete(d) {
			t.Fatal("generation behind must not be complete")
		}
	})
	t.Run("updated replicas short", func(t *testing.T) {
		d := rolloutFixture()
		d.Status.UpdatedReplicas = 1 // 旧版本 Pod 仍在服务的滚动中间态
		if rolloutComplete(d) {
			t.Fatal("old-pods-serving must not be complete")
		}
	})
	t.Run("ready replicas short", func(t *testing.T) {
		d := rolloutFixture()
		d.Status.ReadyReplicas = 1
		if rolloutComplete(d) {
			t.Fatal("not enough ready replicas must not be complete")
		}
	})
	t.Run("unavailable present", func(t *testing.T) {
		d := rolloutFixture()
		d.Status.UnavailableReplicas = 1
		if rolloutComplete(d) {
			t.Fatal("unavailable replicas must not be complete")
		}
	})
	t.Run("nil replicas defaults to one", func(t *testing.T) {
		d := rolloutFixture()
		d.Spec.Replicas = nil
		d.Status.UpdatedReplicas, d.Status.ReadyReplicas = 1, 1
		if !rolloutComplete(d) {
			t.Fatal("default replicas=1 should be complete")
		}
		d.Status.ReadyReplicas = 0
		if rolloutComplete(d) {
			t.Fatal("zero ready with default replicas must not be complete")
		}
	})
}

func TestListPodsInNamespace(t *testing.T) {
	cs := fake.NewSimpleClientset(
		&corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{Name: "oaf-a-1", Namespace: "agent-platform", Labels: map[string]string{LabelKey: "oaf-a"}},
			Status: corev1.PodStatus{
				Phase: corev1.PodRunning,
				ContainerStatuses: []corev1.ContainerStatus{
					{Ready: true, RestartCount: 2},
				},
			},
		},
		&corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{Name: "oaf-a-2", Namespace: "agent-platform", Labels: map[string]string{LabelKey: "oaf-a"}},
			Status: corev1.PodStatus{
				Phase: corev1.PodPending,
				ContainerStatuses: []corev1.ContainerStatus{
					{Ready: false, RestartCount: 0},
				},
			},
		},
		&corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{Name: "oaf-b-1", Namespace: "agent-platform", Labels: map[string]string{LabelKey: "oaf-b"}},
			Status: corev1.PodStatus{
				Phase: corev1.PodRunning,
				ContainerStatuses: []corev1.ContainerStatus{
					{Ready: true, RestartCount: 1},
				},
			},
		},
		&corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{Name: "unlabeled-pod", Namespace: "agent-platform"},
			Status:     corev1.PodStatus{Phase: corev1.PodRunning},
		},
		&corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{Name: "other-ns-pod", Namespace: "other", Labels: map[string]string{LabelKey: "oaf-a"}},
			Status:     corev1.PodStatus{Phase: corev1.PodRunning},
		},
	)
	rc := &RealClient{cs: cs, ns: "agent-platform"}

	grouped, err := rc.ListPodsInNamespace("agent-platform")
	if err != nil {
		t.Fatalf("ListPodsInNamespace: %v", err)
	}
	if len(grouped) != 2 {
		t.Fatalf("groups=%d want 2 (%+v)", len(grouped), grouped)
	}
	if len(grouped["oaf-a"]) != 2 {
		t.Fatalf("oaf-a pods=%d want 2", len(grouped["oaf-a"]))
	}
	if len(grouped["oaf-b"]) != 1 || !grouped["oaf-b"][0].Ready || grouped["oaf-b"][0].Restarts != 1 {
		t.Fatalf("unexpected oaf-b pods: %+v", grouped["oaf-b"])
	}
	if len(cs.Actions()) != 1 {
		t.Fatalf("actions=%d want 1", len(cs.Actions()))
	}
}

func TestPodStatuses(t *testing.T) {
	cs := fake.NewSimpleClientset(
		&corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{Name: "oaf-x-1", Namespace: "agent-platform", Labels: map[string]string{LabelKey: "oaf-x"}},
			Status: corev1.PodStatus{
				Phase: corev1.PodRunning,
				ContainerStatuses: []corev1.ContainerStatus{
					{Ready: true, RestartCount: 3},
				},
			},
		},
		&corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{Name: "oaf-y-1", Namespace: "agent-platform", Labels: map[string]string{LabelKey: "oaf-y"}},
			Status:     corev1.PodStatus{Phase: corev1.PodRunning},
		},
	)
	rc := &RealClient{cs: cs, ns: "agent-platform"}

	pods, err := rc.PodStatuses("agent-platform", LabelKey+"=oaf-x")
	if err != nil {
		t.Fatalf("PodStatuses: %v", err)
	}
	if len(pods) != 1 || pods[0].Name != "oaf-x-1" || !pods[0].Ready || pods[0].Restarts != 3 {
		t.Fatalf("unexpected pods: %+v", pods)
	}
}

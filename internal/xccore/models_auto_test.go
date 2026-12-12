package xccore

import "testing"

func TestParseAutoSpec(t *testing.T) {
	withPtz := []byte(`{"spec":{"available":true},"services":[` +
		`{"iid":2,"properties":[{"iid":2,"type":"ptz-camera"}]},` +
		`{"iid":8,"properties":[],"events":[{"iid":4,"type":"object-motion"}]}]}`)
	spec := parseAutoSpec(withPtz)
	if spec == nil || !spec.PanTilt || !spec.Auto {
		t.Fatalf("ptz spec = %+v", spec)
	}

	fixed := []byte(`{"spec":{"available":true},"services":[{"iid":2,"properties":[{"iid":3,"type":"night-shot"}]}]}`)
	spec = parseAutoSpec(fixed)
	if spec == nil || spec.PanTilt {
		t.Fatalf("fixed spec = %+v", spec)
	}

	if spec = parseAutoSpec([]byte(`{"spec":{"available":false},"services":[]}`)); spec != nil {
		t.Fatalf("unavailable spec = %+v", spec)
	}
	if spec = parseAutoSpec([]byte(`not json`)); spec != nil {
		t.Fatalf("bad spec = %+v", spec)
	}
}

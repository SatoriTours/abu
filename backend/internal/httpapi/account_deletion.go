package httpapi

import (
	"errors"
	"io/fs"
	"log"
	"net/http"
	"os"
	"path/filepath"
)

func (h *Household) deleteAccount(w http.ResponseWriter, r *http.Request) {
	var input struct {
		CurrentPassword string `json:"currentPassword"`
		ConfirmUsername string `json:"confirmUsername"`
	}
	if !decodeAuthBody(w, r, &input) {
		return
	}
	name, err := h.accounts.BeginDeletion(bearerToken(r), input.CurrentPassword, input.ConfirmUsername, authClientKey(r))
	if err != nil {
		writeAuthError(w, err)
		return
	}
	accepted, err := h.completeDeletion(name)
	if err != nil {
		log.Print("household account deletion incomplete; see household recovery instructions")
		if accepted {
			w.WriteHeader(202)
		} else {
			apiError(w, 503, "storage_unavailable")
		}
		return
	}
	w.WriteHeader(204)
}

// name is the canonical member name, loaded from a validated durable intent. Refuse an
// unexpected ownership root; walk by directory handle so a nested link cannot redirect erasure.
func removePrivateDirectory(dir, name string) error {
	if !fs.ValidPath(name) || filepath.Base(name) != name || name == "." {
		return errors.New("invalid deletion intent")
	}
	base, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer base.Close()
	info, err := base.Lstat("household")
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return errors.New("invalid household root")
	}
	root, err := base.OpenRoot("household")
	if err != nil {
		return err
	}
	defer root.Close()
	info, err = root.Lstat(name)
	if err == nil {
		if !info.IsDir() {
			return errors.New("unexpected member directory")
		}
		if err := root.RemoveAll(name); err != nil {
			return err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	f, err := root.Open(".")
	if err != nil {
		return err
	}
	defer f.Close()
	return f.Sync()
}
